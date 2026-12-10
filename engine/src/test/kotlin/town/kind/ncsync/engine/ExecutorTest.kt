package town.kind.ncsync.engine

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The plan carried out against a fake server and a real temp folder, then planned again. */
class ExecutorTest {
    private lateinit var nc: FakeNextcloud
    private lateinit var tmp: File
    private lateinit var root: File
    private lateinit var trash: File
    private val store = InMemoryStateStore()
    private val engine = SyncEngine(store, IgnoreRules.NONE)

    @BeforeTest fun start() {
        nc = FakeNextcloud()
        tmp = Files.createTempDirectory("ncsync-exec").toFile()
        root = File(tmp, "pair").apply { mkdirs() }
        trash = File(tmp, "trash")
    }
    @AfterTest fun stop() { nc.close(); tmp.deleteRecursively() }

    private fun executor(limits: DeleteLimits = DeleteLimits()) = Executor(store, Transfers(nc.dav(), chunkingV2 = false, bulkUpload = true), root, trash, limits, clock = { 1_764_324_000_000 })
    private fun local(rel: String, text: String) = File(root, rel).apply { parentFile.mkdirs(); writeText(text) }
    private fun text(rel: String) = File(root, rel).takeIf { it.isFile }?.readText()
    private fun plan() = engine.plan(localSnapshot(LocalScanner.scan(root.toPath())), nc.snapshot())
    private fun sync(limits: DeleteLimits = DeleteLimits(), allowMassDelete: Boolean = false, plan: Plan = plan()) =
        executor(limits).run(plan, allowMassDelete)

    private fun firstSync() {
        local("a.md", "A"); local("notes/b.md", "B")
        nc.putFile("c.md", "C"); nc.putFile("sub/d.md", "D")
        val same = local("same.md", "S"); nc.putFile("same.md", "S", mtime = same.lastModified())
        val report = sync()
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.toString())
    }

    @Test fun firstSyncBringsBothSidesTogether() {
        firstSync()
        assertEquals("A", nc.text("a.md")); assertEquals("B", nc.text("notes/b.md"))
        assertEquals("C", text("c.md")); assertEquals("D", text("sub/d.md"))
        assertEquals(setOf("a.md", "c.md", "same.md", "notes", "notes/b.md", "sub", "sub/d.md"), store.allRecords().map { it.path }.toSet())
        assertEquals(nc.nodes["a.md"]!!.fileId, store.record("a.md")!!.fileId)
        assertEquals(nc.nodes["notes"]!!.fileId, store.record("notes")!!.fileId)
        // The new small files went up in one bulk request.
        assertEquals(1, nc.requests.count { it.method == "POST" })
        assertTrue(plan().isEmpty, DryRun.format(plan()))
    }

    /** Finding (c), end to end: the skipped file stays on the server, nothing fails, and the next plan is empty. */
    @Test fun aNameThePhoneCantStoreIsSkippedNotFailed() {
        nc.putFile("ok.md", "O"); nc.putFile("2026-12-07 a:b.err", "E")
        val phone = SyncEngine(store, IgnoreRules.NONE, cantStore = PhoneNames::problem)
        val first = phone.plan(localSnapshot(LocalScanner.scan(root.toPath())), nc.snapshot())
        val report = executor().run(first)
        assertTrue(report.failed.isEmpty(), report.toString())
        assertEquals("O", text("ok.md")); assertNull(text("2026-12-07 a:b.err"))
        assertEquals("E", nc.text("2026-12-07 a:b.err"))
        assertTrue(DryRun.summary(first).endsWith(", 1 skipped (a name the phone can't store)"), DryRun.summary(first))
        val again = phone.plan(localSnapshot(LocalScanner.scan(root.toPath())), nc.snapshot())
        assertTrue(again.isEmpty, DryRun.format(again))
        assertEquals(listOf("2026-12-07 a:b.err"), again.classification.unstorable.map { it.first })
    }

    /** Finding (f): a download over an existing file keeps the server's date, and the record has that date. */
    @Test fun aDownloadOverAFileKeepsTheServersDate() {
        firstSync()
        nc.putFile("c.md", "C2", mtime = 1_700_000_000_000)
        val report = sync()
        assertTrue(report.failed.isEmpty(), report.toString())
        assertEquals(1_700_000_000_000, File(root, "c.md").lastModified())
        assertEquals(1_700_000_000_000, store.record("c.md")!!.localMtime)
    }

    /** Finding (d): a download the server cuts off is resumed in the same run, and the run says so. */
    @Test fun aCutOffDownloadIsResumedAndReported() {
        nc.putFile("big.bin", "0123456789"); nc.putFile("small.md", "S")
        nc.cutOnce += "big.bin"
        val report = sync()
        assertTrue(report.failed.isEmpty(), report.toString())
        assertEquals("0123456789", text("big.bin"))
        assertEquals(listOf("big.bin" to 5L), report.resumed)
        assertEquals("bytes=5-", nc.requests.last { it.method == "GET" && it.path!!.endsWith("big.bin") }.getHeader("Range"))
    }

    @Test fun editsAndDeletesOnBothSides() {
        firstSync()
        Thread.sleep(5); local("a.md", "A2")
        nc.putFile("c.md", "C2")
        File(root, "notes/b.md").delete()
        nc.nodes.remove("sub/d.md")
        val report = sync()
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.toString())
        assertEquals("A2", nc.text("a.md"))
        assertEquals("C2", text("c.md"))
        assertNull(nc.nodes["notes/b.md"]); assertEquals(listOf("notes/b.md"), nc.trash)
        assertFalse(File(root, "sub/d.md").exists())
        assertEquals("D", File(trash, "2025-11-28T100000/sub/d.md").readText())
        assertNull(store.record("notes/b.md")); assertNull(store.record("sub/d.md"))
        assertTrue(plan().isEmpty, DryRun.format(plan()))
    }

    @Test fun serverChangedAfterThePlanIsAConflict() {
        firstSync()
        Thread.sleep(5); local("a.md", "mine")
        val p = plan()
        nc.putFile("a.md", "theirs")
        val report = sync(plan = p)
        assertEquals(listOf("a.md"), report.conflicts.map { it.path })
        assertEquals("theirs", nc.text("a.md"))
        assertEquals("mine", text("a.md"))
    }

    @Test fun phoneChangedAfterThePlanIsAConflict() {
        firstSync()
        nc.putFile("c.md", "server edit")
        val p = plan()
        Thread.sleep(5); local("c.md", "phone edit")
        val report = executor().run(p)
        assertEquals(listOf("c.md"), report.conflicts.map { it.path })
        assertEquals("phone edit", text("c.md"))
    }

    @Test fun movesOnEitherSideKeepTheRecords() {
        firstSync()
        // Server renames a file (same file ID); the phone renames a folder.
        val id = nc.nodes["c.md"]!!.fileId
        synchronized(nc) { nc.nodes["c2.md"] = nc.nodes.remove("c.md")!! }
        Files.move(File(root, "notes").toPath(), File(root, "notes2").toPath())
        val report = sync()
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.toString())
        assertEquals("C", text("c2.md")); assertFalse(File(root, "c.md").exists())
        assertEquals("B", nc.text("notes2/b.md")); assertNull(nc.nodes["notes"])
        assertEquals(id, store.record("c2.md")!!.fileId)
        assertNotNull(store.record("notes2/b.md")); assertNull(store.record("notes/b.md"))
        assertTrue(plan().isEmpty, DryRun.format(plan()))
    }

    @Test fun massDeletePausesUntilAllowed() {
        firstSync()
        File(root, "notes").deleteRecursively(); File(root, "a.md").delete()
        val paused = sync(DeleteLimits(maxFiles = 1))
        assertEquals(RunPause.MassDelete(2, 5, DeleteLimits(maxFiles = 1), byCount = true, byShare = false), paused.paused)
        assertTrue(paused.done.isEmpty())
        assertEquals("B", nc.text("notes/b.md"))
        val report = sync(DeleteLimits(maxFiles = 1), allowMassDelete = true)
        assertNull(report.paused)
        assertNull(nc.nodes["notes"]); assertNull(nc.nodes["a.md"])
    }

    @Test fun aLocalFolderWithSomethingNewInItIsNotTrashed() {
        firstSync()
        nc.nodes.keys.filter { it.isAtOrUnder("sub") }.forEach { nc.nodes.remove(it) }
        val p = plan()
        local("sub/new.md", "added after the plan")
        val report = executor().run(p)
        assertEquals(listOf("sub"), report.conflicts.map { it.path })
        assertEquals("added after the plan", text("sub/new.md"))
        assertEquals("D", text("sub/d.md"))
    }

    @Test fun serverFolderChangedAfterThePlanIsNotDeleted() {
        firstSync()
        File(root, "sub").deleteRecursively()
        val p = plan()
        nc.putFile("sub/late.md", "added after the plan")
        val report = sync(plan = p)
        assertEquals(listOf("sub"), report.conflicts.map { it.path })
        assertEquals("added after the plan", nc.text("sub/late.md"))
    }

    @Test fun serverFolderDeleteSendsNoIfMatch() {
        firstSync()
        File(root, "sub").deleteRecursively()
        val report = sync()
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.toString())
        assertNull(nc.nodes["sub"]); assertEquals(listOf("sub"), nc.trash)
        val delete = nc.requests.single { it.method == "DELETE" }
        assertNull(delete.getHeader("If-Match"))
        // It listed the folder just before.
        val i = nc.requests.indexOf(delete)
        assertEquals("PROPFIND", nc.requests[i - 1].method)
        assertTrue(store.allRecords().none { it.path.isAtOrUnder("sub") })
    }

    @Test fun serverFileEditedInsideAFolderAfterThePlanStopsItsDelete() {
        firstSync()
        File(root, "sub").deleteRecursively()
        val p = plan()
        nc.putFile("sub/d.md", "edited after the plan")
        val report = sync(plan = p)
        assertEquals(listOf("sub"), report.conflicts.map { it.path })
        assertEquals("edited after the plan", nc.text("sub/d.md"))
    }

    @Test fun serverFileGoneFromAFolderAfterThePlanStopsItsDelete() {
        firstSync()
        nc.putFile("sub/e.md", "E"); assertTrue(sync().conflicts.isEmpty())
        File(root, "sub").deleteRecursively()
        val p = plan()
        nc.nodes.remove("sub/e.md")
        val report = sync(plan = p)
        assertEquals(listOf("sub"), report.conflicts.map { it.path })
        assertEquals("D", nc.text("sub/d.md"))
    }

    @Test fun serverFolderReplacedAfterThePlanIsNotDeleted() {
        firstSync()
        File(root, "sub").deleteRecursively()
        val p = plan()
        // Same paths and contents, but a new folder and file (new file IDs).
        nc.nodes.keys.filter { it.isAtOrUnder("sub") }.forEach { nc.nodes.remove(it) }
        val d = nc.putFile("sub/d.md", "D")
        nc.nodes["sub/d.md"] = d.copy(etag = store.record("sub/d.md")!!.etag)
        val report = sync(plan = p)
        assertEquals(listOf("sub"), report.conflicts.map { it.path })
        assertEquals("D", nc.text("sub/d.md"))
    }

    @Test fun emptyTrashRemovesOnlyOldRunFolders() {
        // The executor's clock is 2025-11-28T10:00:00Z.
        val old = File(trash, "2025-10-01T090000").apply { mkdirs(); File(this, "x.md").writeText("x") }
        val recent = File(trash, "2025-11-20T090000").apply { mkdirs() }
        val other = File(trash, "not-a-run").apply { mkdirs() }
        assertEquals(listOf(old), executor().emptyTrash(keepDays = 30))
        assertFalse(old.exists()); assertTrue(recent.exists()); assertTrue(other.exists())
        assertEquals(listOf(recent), executor().emptyTrash(keepDays = 0))
    }

    @Test fun eachRunEmptiesTrashOlderThanThirtyDays() {
        val old = File(trash, "2025-10-01T090000").apply { mkdirs() }
        val recent = File(trash, "2025-11-20T090000").apply { mkdirs() }
        sync()
        assertFalse(old.exists()); assertTrue(recent.exists())
    }

    @Test fun manyTransfersAtOnce() {
        firstSync()
        Thread.sleep(5)
        for (i in 1..20) { nc.putFile("down/f$i.md", "server $i"); local("up/g$i.md", "phone $i") }
        local("notes/b.md", "B edited")
        nc.putFile("c.md", "C edited")
        // Count requests in flight at once, on the client side.
        val inFlight = java.util.concurrent.atomic.AtomicInteger(); var most = 0
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { c ->
            val n = inFlight.incrementAndGet(); synchronized(this) { most = maxOf(most, n) }
            try { Thread.sleep(20); c.proceed(c.request()) } finally { inFlight.decrementAndGet() }
        }.build()
        val dav = nc.dav().let { WebDav(http, it.account, it.userId, "pair") }
        val report = Executor(store, Transfers(dav, chunkingV2 = false, bulkUpload = false), root, trash, parallelism = 8).run(plan())
        assertTrue(most in 2..8, "at most $most request(s) at once")
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.toString())
        for (i in 1..20) { assertEquals("server $i", text("down/f$i.md")); assertEquals("phone $i", nc.text("up/g$i.md")) }
        assertEquals("B edited", nc.text("notes/b.md")); assertEquals("C edited", text("c.md"))
        assertEquals(nc.nodes["up/g7.md"]!!.etag, store.record("up/g7.md")!!.etag)
        assertTrue(plan().isEmpty, DryRun.format(plan()))
    }

    /** A WebDav client that counts [method] requests in flight at once. Returns it and a reader for the most seen. */
    private fun countingDav(method: String): Pair<WebDav, () -> Int> {
        val inFlight = java.util.concurrent.atomic.AtomicInteger(); val most = java.util.concurrent.atomic.AtomicInteger()
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { c ->
            if (c.request().method != method) return@addInterceptor c.proceed(c.request())
            most.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            try { Thread.sleep(20); c.proceed(c.request()) } finally { inFlight.decrementAndGet() }
        }.build()
        return nc.dav().let { WebDav(http, it.account, it.userId, "pair") } to { most.get() }
    }

    @Test fun newFilesTooBigForBulkGoUpSeveralAtOnce() {
        firstSync()
        for (i in 1..12) local("up/g$i.md", "phone $i")
        val (dav, most) = countingDav("PUT")
        val report = Executor(store, Transfers(dav, chunkingV2 = false, bulkUpload = false), root, trash, parallelism = 4).run(plan())
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.toString())
        assertTrue(most() in 2..4, "at most ${most()} PUT(s) at once")
        for (i in 1..12) assertEquals("phone $i", nc.text("up/g$i.md"))
        assertTrue(plan().isEmpty, DryRun.format(plan()))
    }

    @Test fun whatABulkBatchLeavesIsSentAgainSeveralAtOnce() {
        firstSync()
        for (i in 1..8) local("up/h$i.md", "phone $i")
        // The bulk request fails, so every file in the batch falls back to PUT.
        nc.server.dispatcher.let { inner ->
            nc.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                    if (request.method == "POST") okhttp3.mockwebserver.MockResponse().setResponseCode(500) else inner.dispatch(request)
            }
        }
        val (dav, most) = countingDav("PUT")
        val report = Executor(store, Transfers(dav, chunkingV2 = false, bulkUpload = true), root, trash, parallelism = 4).run(plan())
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.toString())
        assertTrue(most() in 2..4, "at most ${most()} PUT(s) at once")
        for (i in 1..8) assertEquals("phone $i", nc.text("up/h$i.md"))
        assertEquals(nc.nodes["up/h3.md"]!!.etag, store.record("up/h3.md")!!.etag)
    }

    @Test fun progressCountsEveryActionOnce() {
        // Folders, bulk uploads, a download and a same-on-both-sides file: each action counted once, ending at the total.
        local("a.md", "A"); local("notes/b.md", "B"); for (i in 1..5) local("up/h$i.md", "$i")
        nc.putFile("c.md", "C"); nc.putFile("sub/d.md", "D")
        val plan = plan()
        val ticks = mutableListOf<Pair<Int, Int>>()
        val batches = mutableListOf<Int>()
        val report = Executor(store, Transfers(nc.dav(), chunkingV2 = false, bulkUpload = true), root, trash,
            progress = { finished, total, _ -> ticks += finished to total }, batchStarted = { batches += it }).run(plan)
        assertEquals(listOf(7), batches, "the seven new phone files went up as one batch, announced once")
        assertTrue(report.failed.isEmpty(), report.toString())
        val total = plan.actions.count { it !is Action.Conflict }
        assertTrue(ticks.isNotEmpty() && ticks.all { it.second == total }, ticks.toString())
        assertEquals(ticks.map { it.first }.sorted(), ticks.map { it.first }, "finished only goes up")
        assertEquals(total, ticks.last().first)
    }

    @Test fun aRunStopsWhenTheNetworkGoes() {
        // Seen on the phone: it dozed partway through, and every later file failed on its own
        // (29,574 of them), so the run ended as a success with a huge detail and wasn't retried.
        for (i in 1..20) nc.putFile("dl/f$i.md", "$i")
        val plan = plan()
        nc.server.shutdown()
        val ticks = mutableListOf<Int>()
        val e = runCatching {
            Executor(store, Transfers(nc.dav(), chunkingV2 = false), root, trash, parallelism = 1,
                progress = { finished, _, _ -> ticks += finished }).run(plan)
        }.exceptionOrNull()
        assertNotNull(e, "the run should stop, not report every file as failed")
        assertTrue(e.isNetworkGone(), e.toString())
        // The one tick is the dl folder, made on the phone before any download.
        assertEquals(listOf(1), ticks, "no download after the first was tried")
    }

    @Test fun aStoppedRunEndsBetweenFilesAndKeepsWhatItDid() {
        // Seen on the tablet: Android timed out a long first sync's job and started it again,
        // while the old run went on downloading into the folder the new run was planning against.
        for (i in 1..20) nc.putFile("dl/f$i.md", "$i")
        val plan = plan()
        var finished = 0
        val report = Executor(store, Transfers(nc.dav(), chunkingV2 = false), root, trash, parallelism = 1,
            progress = { f, _, _ -> finished = f }, stopped = { finished >= 6 }).run(plan)
        assertTrue(report.stopped)
        // The dl folder, then five downloads; nothing after the stop.
        assertEquals(6, report.done.size)
        assertEquals(5, File(root, "dl").list()!!.size)
        assertTrue(report.failed.isEmpty())
        // What was done is recorded, so the next plan has only the rest to do.
        assertEquals(15, plan().actions.size)
    }

    @Test fun trashMustBeOutsideThePair() {
        val e = runCatching { Executor(store, Transfers(nc.dav(), chunkingV2 = false), root, File(root, ".trash")) }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
    }
}
