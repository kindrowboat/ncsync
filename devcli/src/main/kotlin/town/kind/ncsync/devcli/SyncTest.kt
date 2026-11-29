package town.kind.ncsync.devcli

import okhttp3.OkHttpClient
import town.kind.ncsync.engine.Account
import town.kind.ncsync.engine.Action
import town.kind.ncsync.engine.Executor
import town.kind.ncsync.engine.IgnoreRules
import town.kind.ncsync.engine.InMemoryStateStore
import town.kind.ncsync.engine.LocalScanner
import town.kind.ncsync.engine.Plan
import town.kind.ncsync.engine.RemoteLister
import town.kind.ncsync.engine.ServerInfo
import town.kind.ncsync.engine.SyncEngine
import town.kind.ncsync.engine.Transfers
import town.kind.ncsync.engine.WebDav
import town.kind.ncsync.engine.localSnapshot
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * The hand-run executor test. A folder pair between a temporary local folder
 * and a new `<remote>/sync-test/run-<time>/` on the server, synced a few times:
 * bulk upload, a server edit and delete coming down, a folder delete going up
 * (the folder listed again just before, both when it should go and when it
 * should be refused),
 * and a look in the trash bin. Deletes happen only inside the run folder, and
 * land in Nextcloud's trash. The local folder is removed at the end.
 */
internal fun syncTest(http0: OkHttpClient, account: Account, info: ServerInfo, remote: String) {
    val methods = mutableListOf<String>()
    val http = http0.newBuilder().addInterceptor { c -> synchronized(methods) { methods += c.request().method }; c.proceed(c.request()) }.build()
    val run = "run-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    val pairPath = "$remote/sync-test/$run"
    Transfers(WebDav(http, account, info.userId, remote), false).run { mkdir("sync-test"); mkdir("sync-test/$run") }
    val dav = WebDav(http, account, info.userId, pairPath)
    val t = Transfers(dav, info.chunkingV2, chunkSize = 5L * 1024 * 1024, bulkUpload = info.bulkUpload)
    val tmp = Files.createTempDirectory("ncsync-sync-test").toFile()
    val root = File(tmp, "pair").apply { mkdirs() }
    val store = InMemoryStateStore()
    val engine = SyncEngine(store, IgnoreRules.NONE)
    val exec = Executor(store, t, root, File(tmp, "trash"))
    var bad = 0
    fun pass(s: String) = println("  PASS  $s")
    fun failed(s: String) { bad++; println("  FAIL  $s") }
    fun note(s: String) = println("  INFO  $s")
    fun local(rel: String, text: String) = File(root, rel).apply { parentFile.mkdirs(); writeText(text) }
    fun plan(): Plan = engine.plan(localSnapshot(LocalScanner.scan(root.toPath())), RemoteLister(dav).snapshot(store).snapshot)
    fun sync(label: String, p: Plan = plan()): List<Action.Conflict> {
        synchronized(methods) { methods.clear() }
        val r = exec.run(p)
        val m = synchronized(methods) { methods.groupingBy { it }.eachCount() }
        note("$label: ${r.done.size} done, ${r.conflicts.size} conflict(s), ${r.failed.size} failed; requests $m")
        r.failed.forEach { (a, e) -> failed("$label: ${a.path}: $e") }
        return r.conflicts
    }

    println("Pair: /$pairPath/ <-> a temporary local folder (bulk upload: ${if (info.bulkUpload) "yes" else "no"})")
    try {
        println("\nFirst sync: new files go up")
        local("a.md", "A"); local("notes/b.md", "B"); local("notes/c.md", "C"); local("gone/x.md", "X"); local("keep/y.md", "Y")
        sync("first sync")
        val posts = synchronized(methods) { methods.count { it == "POST" } }
        val listed = dav.listAll().associateBy { it.path }
        if (listOf("a.md", "notes/b.md", "notes/c.md", "gone/x.md", "keep/y.md").all { listed[it]?.size == 1L }) pass("all five files are on the server")
        else failed("server has: ${listed.keys.sorted()}")
        if (!info.bulkUpload) note("the server has no bulk upload; plain PUT was used")
        else if (posts >= 1) pass("bulk upload was used ($posts POST)") else failed("no bulk POST was sent")
        val putsAfterBulk = synchronized(methods) { methods.count { it == "PUT" } }
        if (info.bulkUpload) { if (putsAfterBulk == 0) pass("no file fell back to PUT") else failed("$putsAfterBulk file(s) fell back to PUT") }
        val rec = store.record("a.md")
        if (rec != null && rec.etag == listed["a.md"]?.etag && rec.fileId == listed["a.md"]?.fileId) pass("bulk reply's ETag and file ID match the listing")
        else failed("record ${rec?.etag}/${rec?.fileId}, listing ${listed["a.md"]?.etag}/${listed["a.md"]?.fileId}")
        val notesRec = store.record("notes")
        if (notesRec != null && notesRec.fileId > 0 && notesRec.fileId == listed["notes"]?.fileId) pass("MKCOL sent the folder's file ID (${notesRec.fileId})")
        else note("MKCOL gave no usable file ID (record ${notesRec?.fileId}, listing ${listed["notes"]?.fileId})")
        if (plan().isEmpty) pass("planning again finds nothing to do") else failed("still to do after the first sync")

        println("\nServer edit and server delete come down")
        Thread.sleep(1100)   // server mtimes are to the second
        val newA = File(tmp, "a-server.md").apply { writeText("A, edited on the server") }
        t.upload("a.md", newA, ifMatch = listed["a.md"]!!.etag)
        t.deleteRemote("notes/c.md", listed["notes/c.md"]!!.etag)
        sync("second sync")
        if (File(root, "a.md").readText() == "A, edited on the server") pass("the server edit was downloaded") else failed("a.md is \"${File(root, "a.md").readText()}\"")
        val trashed = File(tmp, "trash").walkTopDown().filter { it.isFile && it.name == "c.md" }.toList()
        if (!File(root, "notes/c.md").exists() && trashed.size == 1) pass("the server delete moved the phone copy to the app trash") else failed("notes/c.md: local ${File(root, "notes/c.md").exists()}, in trash ${trashed.size}")

        println("\nFolder delete goes up, after listing the folder again")
        File(root, "gone").deleteRecursively()
        val c3 = sync("third sync")
        if (c3.isEmpty() && dav.stat("gone") == null) pass("the folder matched its records: deleted")
        else failed("gone/ is still there; conflicts ${c3.map { it.path }}")

        println("\nFolder delete when the server folder changed after the plan")
        File(root, "keep").deleteRecursively()
        val p = plan()
        t.upload("keep/late.md", File(tmp, "late.md").apply { writeText("added after the plan") }, ifMatch = null)
        val c4 = sync("fourth sync", p)
        if (c4.any { it.path == "keep" } && dav.stat("keep/late.md") != null) pass("a file added after the plan: a conflict, and keep/ is still there")
        else failed("keep/: conflicts ${c4.map { it.path }}, late.md there: ${dav.stat("keep/late.md") != null}")

        println("\nTrash bin")
        val inTrash = dav.trashbinOriginalLocations()
        when {
            inTrash == null -> note("couldn't list the trash bin")
            inTrash.none { run in it } -> {
                note("nothing in the trash names $run; ${inTrash.size} item(s) in all, the last few:")
                inTrash.takeLast(5).forEach { note("  in the trash: \"$it\"") }
            }
            else -> inTrash.filter { run in it }.forEach { note("in the trash from this run: \"$it\"") }
        }
        when {
            inTrash == null -> {}
            "$pairPath/notes/c.md" in inTrash && "$pairPath/gone" in inTrash -> pass("both deletes are in Nextcloud's trash bin")
            else -> failed("the trash bin doesn't show $pairPath/notes/c.md and $pairPath/gone")
        }
    } catch (e: Exception) {
        failed("stopped: ${e.message}")
    } finally {
        tmp.deleteRecursively()
    }
    println(if (bad == 0) "\nAll checks passed. Left on the server: /$pairPath/ (and two items in the trash bin)" else "\n$bad check(s) failed. Left on the server: /$pairPath/")
    if (bad > 0) kotlin.system.exitProcess(1)
}
