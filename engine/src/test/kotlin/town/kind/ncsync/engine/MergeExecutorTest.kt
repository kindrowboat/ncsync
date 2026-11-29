package town.kind.ncsync.engine

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Merges and conflict copies, against the fake server and a real temp folder. */
class MergeExecutorTest {
    private lateinit var nc: FakeNextcloud
    private lateinit var tmp: File
    private lateinit var root: File
    private lateinit var trash: File
    private val store = InMemoryStateStore()
    private val bases = InMemoryBaseStore()
    private val engine = SyncEngine(store, IgnoreRules.NONE)

    @BeforeTest fun start() {
        nc = FakeNextcloud()
        tmp = Files.createTempDirectory("ncsync-merge").toFile()
        root = File(tmp, "pair").apply { mkdirs() }
        trash = File(tmp, "trash")
    }
    @AfterTest fun stop() { nc.close(); tmp.deleteRecursively() }

    private fun executor(withBases: Boolean = true) = Executor(
        store, Transfers(nc.dav(), chunkingV2 = false, bulkUpload = true), root, trash,
        clock = { 1_764_324_000_000 }, bases = if (withBases) bases else null, zone = ZoneOffset.UTC,
    )
    private fun local(rel: String, text: String, mtime: Long? = null) =
        File(root, rel).apply { parentFile.mkdirs(); writeText(text); mtime?.let { setLastModified(it) } }
    private fun text(rel: String) = File(root, rel).takeIf { it.isFile }?.readText()
    private fun plan() = engine.plan(localSnapshot(LocalScanner.scan(root.toPath())), nc.snapshot())
    private fun sync(withBases: Boolean = true, plan: Plan = plan()) = executor(withBases).run(plan)
    private fun clean(r: RunReport) = assertTrue(r.conflicts.isEmpty() && r.failed.isEmpty(), r.toString())
    private fun assertSettled() { val p = plan(); assertTrue(p.isEmpty, DryRun.format(p)) }
    private fun baseOf(rel: String) = bases.get(store.record(rel)!!)?.decodeToString()

    private val stamp = Instant.parse("2026-11-29T10:15:30Z").toEpochMilli()
    private fun copyName(leaf: String, n: Int = 1) = ConflictNames.copyLeaf(leaf, stamp, ZoneOffset.UTC, n)

    /** n.md synced on both sides, with a base. */
    private fun synced(content: String = "l1\nl2\nl3\n", name: String = "n.md") {
        local(name, content)
        clean(sync())
        assertEquals(content, nc.text(name))
    }

    private fun both(localText: String, serverText: String, name: String = "n.md", localMtime: Long = stamp) {
        local(name, localText, localMtime)
        nc.putFile(name, serverText)
    }

    private fun allPaths(rel: String = "") = (File(root, rel).listFiles().orEmpty().map { it.name }.sorted())

    // ---- names ----

    @Test fun copyNames() {
        val t = stamp
        fun n(leaf: String, k: Int = 1) = ConflictNames.copyLeaf(leaf, t, ZoneOffset.UTC, k)
        assertEquals("n (conflicted copy 2026-11-29 101530).md", n("n.md"))
        assertEquals("a.tar (conflicted copy 2026-11-29 101530).gz", n("a.tar.gz"))
        assertEquals(".gitignore (conflicted copy 2026-11-29 101530)", n(".gitignore"))
        assertEquals(".a (conflicted copy 2026-11-29 101530).b", n(".a.b"))
        assertEquals("README (conflicted copy 2026-11-29 101530)", n("README"))
        assertEquals("n (conflicted copy 2026-11-29 101530 2).md", n("n.md", 2))
        assertEquals("n (conflicted copy 2026-11-29 101530 3).md", n("n.md", 3))
        assertEquals("trailing (conflicted copy 2026-11-29 101530).", n("trailing."))
    }

    // ---- merging ----

    @Test fun editsOnDifferentLinesMergeOnBothSidesAndTheBaseUpdates() {
        synced()
        Thread.sleep(5)
        local("n.md", "L1\nl2\nl3\n"); nc.putFile("n.md", "l1\nl2\nL3\n")
        val r = sync()
        clean(r)
        assertEquals(listOf<Resolution>(Resolution.Merged("n.md")), r.resolved)
        assertEquals("L1\nl2\nL3\n", text("n.md")); assertEquals("L1\nl2\nL3\n", nc.text("n.md"))
        assertEquals(listOf("n.md"), allPaths())
        assertEquals("L1\nl2\nL3\n", baseOf("n.md"))
        assertTrue(File(root, ".n.md.merge.ncsync-part").exists().not())
        assertSettled()
        // A second round of edits merges against the new base, not the old one.
        Thread.sleep(5)
        local("n.md", "L1\nl2\nL3\nmore\n"); nc.putFile("n.md", "top\nL1\nl2\nL3\n")
        clean(sync())
        assertEquals("top\nL1\nl2\nL3\nmore\n", nc.text("n.md")); assertEquals(nc.text("n.md"), text("n.md"))
        assertSettled()
    }

    @Test fun theMergeUploadSendsIfMatchOfThePlansEtag() {
        synced()
        val planned = store.record("n.md")!!.etag
        Thread.sleep(5)
        local("n.md", "L1\nl2\nl3\n"); nc.putFile("n.md", "l1\nl2\nL3\n")
        val serverEtag = nc.nodes["n.md"]!!.etag
        val before = nc.requests.size
        clean(sync())
        val put = nc.requests.drop(before).single { it.method == "PUT" && it.requestUrl!!.encodedPath.endsWith("/n.md") }
        assertEquals("\"$serverEtag\"", put.getHeader("If-Match"))
        assertFalse(planned == serverEtag)
    }

    @Test fun sameLineEditsKeepBothVersions() {
        synced()
        Thread.sleep(5)
        both("A\nl2\nl3\n", "B\nl2\nl3\n")
        val r = sync()
        clean(r)
        val copy = copyName("n.md")
        assertEquals(listOf<Resolution>(Resolution.KeptBoth("n.md", copy, Side.LOCAL)), r.resolved)
        assertEquals("B\nl2\nl3\n", text("n.md")); assertEquals("A\nl2\nl3\n", text(copy))
        assertEquals("B\nl2\nl3\n", nc.text("n.md")); assertEquals("A\nl2\nl3\n", nc.text(copy))
        assertEquals(listOf("n.md", copy).sorted(), allPaths())
        assertEquals("B\nl2\nl3\n", baseOf("n.md")); assertEquals("A\nl2\nl3\n", baseOf(copy))
        assertSettled()
    }

    @Test fun identicalEditsAreJustSynced() {
        synced()
        Thread.sleep(5)
        both("X\nl2\nl3\n", "X\nl2\nl3\n")
        val before = nc.requests.size
        val r = sync()
        clean(r)
        assertEquals(listOf<Resolution>(Resolution.Same("n.md")), r.resolved)
        assertEquals(listOf("n.md"), allPaths())
        assertEquals("X\nl2\nl3\n", text("n.md")); assertEquals("X\nl2\nl3\n", nc.text("n.md"))
        assertTrue(nc.requests.drop(before).none { it.method == "PUT" })
        assertEquals("X\nl2\nl3\n", baseOf("n.md"))
        assertSettled()
    }

    @Test fun identicalEditsAreSyncedEvenWithoutBases() {
        synced()
        Thread.sleep(5)
        both("X\nl2\nl3\n", "X\nl2\nl3\n")
        val r = sync(withBases = false)
        clean(r)
        assertEquals(listOf<Resolution>(Resolution.Same("n.md")), r.resolved)
        assertEquals(listOf("n.md"), allPaths())
    }

    @Test fun withoutABaseStoreEveryDoubleChangeKeepsBoth() {
        synced()
        Thread.sleep(5)
        both("L1\nl2\nl3\n", "l1\nl2\nL3\n")
        val r = sync(withBases = false)
        clean(r)
        val copy = copyName("n.md")
        assertEquals("l1\nl2\nL3\n", text("n.md")); assertEquals("L1\nl2\nl3\n", text(copy))
        assertEquals("L1\nl2\nl3\n", nc.text(copy)); assertEquals("l1\nl2\nL3\n", nc.text("n.md"))
    }

    @Test fun noBaseMeansACopyNotAMerge() {
        // Synced before bases existed: the record is there, the base isn't.
        local("n.md", "l1\nl2\nl3\n")
        clean(sync(withBases = false))
        assertNull(bases.get(store.record("n.md")!!))
        Thread.sleep(5)
        both("L1\nl2\nl3\n", "l1\nl2\nL3\n")
        clean(sync())
        val copy = copyName("n.md")
        assertEquals("l1\nl2\nL3\n", nc.text("n.md")); assertEquals("L1\nl2\nl3\n", nc.text(copy))
        assertEquals("l1\nl2\nL3\n", text("n.md")); assertEquals("L1\nl2\nl3\n", text(copy))
    }

    @Test fun aStaleBaseIsNeverUsed() {
        synced()
        val rec = store.record("n.md")!!
        // A base saved for an earlier state of this file. If it were used, "l1" lines would look
        // untouched on the server and the phone's edit to line 3 would be dropped.
        bases.put(rec.copy(localMtime = rec.localMtime - 1000), "L1\nl2\nl3\n".toByteArray())
        assertNull(bases.get(rec))
        Thread.sleep(5)
        both("L1\nl2\nl3\n", "l1\nl2\nL3\n")
        clean(sync())
        val copy = copyName("n.md")
        assertEquals("L1\nl2\nl3\n", nc.text(copy)); assertEquals("L1\nl2\nl3\n", text(copy))
        assertEquals("l1\nl2\nL3\n", nc.text("n.md")); assertEquals("l1\nl2\nL3\n", text("n.md"))
    }

    @Test fun aBaseForAnOlderEtagIsNotUsedEither() {
        synced()
        val rec = store.record("n.md")!!
        bases.put(rec.copy(etag = "older"), "zzz\n".toByteArray())
        Thread.sleep(5)
        both("L1\nl2\nl3\n", "l1\nl2\nL3\n")
        clean(sync())
        assertTrue(allPaths().size == 2)
        assertEquals("l1\nl2\nL3\n", nc.text("n.md"))
    }

    @Test fun binaryFilesKeepBoth() {
        local("pic.png", "binary-ish"); clean(sync())
        Thread.sleep(5)
        both("phone version", "server version", name = "pic.png")
        clean(sync())
        val copy = copyName("pic.png")
        assertEquals("server version", text("pic.png")); assertEquals("phone version", text(copy))
        assertEquals("phone version", nc.text(copy))
        assertNull(bases.paths().firstOrNull { it.startsWith("pic") })
    }

    @Test fun filesOverTheLimitKeepBoth() {
        val big = "x\n".repeat(TextMerge.MAX_BYTES / 2 + 10)
        synced(big, "big.md")
        assertEquals(0, bases.paths().count { it == "big.md" })
        Thread.sleep(5)
        both(big + "phone\n", big + "server\n", name = "big.md")
        val before = nc.requests.size
        clean(sync())
        val copy = copyName("big.md")
        assertEquals(big + "server\n", text("big.md")); assertEquals(big + "phone\n", text(copy))
        assertEquals(big + "phone\n", nc.text(copy)); assertEquals(big + "server\n", nc.text("big.md"))
    }

    @Test fun newOnBothSidesWithDifferentContentKeepsBoth() {
        local("n.md", "mine", stamp); nc.putFile("n.md", "theirs, longer")
        val r = sync()
        clean(r)
        val copy = copyName("n.md")
        assertEquals(listOf<Resolution>(Resolution.KeptBoth("n.md", copy, Side.LOCAL)), r.resolved)
        assertEquals("theirs, longer", text("n.md")); assertEquals("mine", text(copy))
        assertEquals("theirs, longer", nc.text("n.md")); assertEquals("mine", nc.text(copy))
        assertSettled()
    }

    @Test fun copiesInsideFoldersStayBesideTheOriginal() {
        local("dir/sub/n.md", "mine", stamp); nc.putFile("dir/sub/n.md", "theirs, longer")
        clean(sync())
        assertEquals("mine", nc.text("dir/sub/" + copyName("n.md")))
        assertEquals("mine", text("dir/sub/" + copyName("n.md")))
        assertSettled()
    }

    // ---- file against folder ----

    @Test fun aFileOnThePhoneAndAFolderOnTheServerFolderKeepsTheName() {
        local("t", "just a file", stamp); nc.putFile("t/inner.md", "inside")
        val r = sync()
        clean(r)
        val copy = copyName("t")
        assertEquals(listOf<Resolution>(Resolution.KeptBoth("t", copy, Side.LOCAL)), r.resolved)
        assertTrue(File(root, "t").isDirectory); assertEquals("inside", text("t/inner.md"))
        assertEquals("just a file", text(copy)); assertEquals("just a file", nc.text(copy))
        assertTrue(nc.nodes["t"]!!.isDir); assertEquals("inside", nc.text("t/inner.md"))
        assertSettled()
    }

    @Test fun aFileOnTheServerAndAFolderOnThePhoneFolderKeepsTheName() {
        nc.putFile("t", "server file", mtime = stamp); local("t/inner.md", "phone inside")
        val oldId = nc.nodes["t"]!!.fileId
        val r = sync()
        clean(r)
        val copy = copyName("t")
        assertEquals(listOf<Resolution>(Resolution.KeptBoth("t", copy, Side.REMOTE)), r.resolved)
        assertTrue(nc.nodes["t"]!!.isDir); assertEquals("phone inside", nc.text("t/inner.md"))
        assertEquals("server file", nc.text(copy)); assertEquals(oldId, nc.nodes[copy]!!.fileId)   // moved, not copied
        assertTrue(File(root, "t").isDirectory); assertEquals("phone inside", text("t/inner.md"))
        assertEquals("server file", text(copy))
        assertTrue(nc.trash.isEmpty())
        val move = nc.requests.single { it.method == "MOVE" }
        assertNotNull(move.getHeader("If-Match"))
        assertSettled()
    }

    @Test fun aSyncedFileThatBecameAFolderOnTheServerAlsoSettles() {
        synced("old\n", "t")   // no extension
        Thread.sleep(5)
        local("t", "phone edit\n", stamp)
        synchronized(nc) { nc.nodes.remove("t"); nc.mkdir("t"); nc.putFile("t/in.md", "in") }
        val r = sync()
        clean(r)
        assertTrue(File(root, "t").isDirectory)
        assertEquals("phone edit\n", text(copyName("t")))
        assertSettled()
    }

    // ---- name collisions ----

    @Test fun aCopyNameTakenOnThePhoneGetsTwo() {
        synced()
        Thread.sleep(5)
        both("A\nl2\nl3\n", "B\nl2\nl3\n")
        local(copyName("n.md"), "something else", stamp - 5000)
        clean(sync())
        assertEquals("A\nl2\nl3\n", text(copyName("n.md", 2))); assertEquals("something else", text(copyName("n.md")))
        assertEquals("A\nl2\nl3\n", nc.text(copyName("n.md", 2)))
        assertSettled()
    }

    @Test fun aCopyNameTakenOnTheServerGetsTwoThenThree() {
        synced()
        Thread.sleep(5)
        both("A\nl2\nl3\n", "B\nl2\nl3\n")
        nc.putFile(copyName("n.md"), "server one"); nc.putFile(copyName("n.md", 2), "server two")
        clean(sync())
        assertEquals("A\nl2\nl3\n", nc.text(copyName("n.md", 3))); assertEquals("A\nl2\nl3\n", text(copyName("n.md", 3)))
        assertEquals("server one", text(copyName("n.md"))); assertEquals("server two", nc.text(copyName("n.md", 2)))
        assertSettled()
    }

    // ---- races ----

    @Test fun aPhoneFileChangedAfterPlanningIsReportedAndNothingIsRenamed() {
        synced()
        Thread.sleep(5)
        both("L1\nl2\nl3\n", "l1\nl2\nL3\n")
        val p = plan()
        Thread.sleep(5); local("n.md", "edited again\n")
        val r = sync(plan = p)
        assertEquals(listOf("n.md"), r.conflicts.map { it.path })
        assertTrue(r.resolved.isEmpty() && r.failed.isEmpty())
        assertEquals(listOf("n.md"), allPaths()); assertEquals("edited again\n", text("n.md"))
        assertEquals("l1\nl2\nL3\n", nc.text("n.md"))
    }

    @Test fun aPhoneFileChangedAfterPlanningIsNotRenamedWhenKeepingBoth() {
        local("n.md", "mine", stamp); nc.putFile("n.md", "theirs, longer")
        val p = plan()
        Thread.sleep(5); local("n.md", "edited again")
        val r = sync(plan = p)
        assertEquals(listOf("n.md"), r.conflicts.map { it.path })
        assertEquals(listOf("n.md"), allPaths()); assertEquals("edited again", text("n.md"))
        assertEquals("theirs, longer", nc.text("n.md")); assertEquals(1, nc.nodes.keys.count { it.endsWith(".md") })
    }

    @Test fun aServerFileChangedAfterPlanningIsReportedAndThePhoneIsUntouched() {
        synced()
        Thread.sleep(5)
        both("L1\nl2\nl3\n", "l1\nl2\nL3\n")
        val p = plan()
        nc.putFile("n.md", "server moved on\n")
        val r = sync(plan = p)
        assertEquals(listOf("n.md"), r.conflicts.map { it.path })
        assertEquals("L1\nl2\nl3\n", text("n.md")); assertEquals(listOf("n.md"), allPaths())
        assertEquals("server moved on\n", nc.text("n.md"))
        // The next run sees the new state and finishes the job.
        clean(sync())
        assertSettled()
    }

    @Test fun aServerChangeBetweenTheReadAndTheUploadIsA412AndNothingIsWrittenOnThePhone() {
        synced()
        Thread.sleep(5)
        both("L1\nl2\nl3\n", "l1\nl2\nL3\n")
        val inner = nc.server.dispatcher
        var sneaked = false
        nc.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "PUT" && !sneaked) { sneaked = true; nc.putFile("n.md", "sneaky\n") }
                return inner.dispatch(request)
            }
        }
        val r = sync()
        assertTrue(sneaked)
        assertEquals(listOf("n.md"), r.conflicts.map { it.path })
        assertEquals("L1\nl2\nl3\n", text("n.md")); assertEquals(listOf("n.md"), allPaths())
        assertEquals("sneaky\n", nc.text("n.md"))
    }

    @Test fun aPhoneEditBetweenTheUploadAndTheWriteIsReportedAndKeptOnThePhone() {
        synced()
        Thread.sleep(5)
        both("L1\nl2\nl3\n", "l1\nl2\nL3\n")
        val inner = nc.server.dispatcher
        nc.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val res = inner.dispatch(request)
                if (request.method == "PUT") local("n.md", "typed meanwhile\n")
                return res
            }
        }
        val r = sync()
        assertEquals(listOf("n.md"), r.conflicts.map { it.path })
        assertEquals("typed meanwhile\n", text("n.md")); assertEquals(listOf("n.md"), allPaths())
    }

    @Test fun aServerFileChangedAfterPlanningIsNotMovedAwayFromAFolder() {
        nc.putFile("t", "server file", mtime = stamp); local("t/inner.md", "phone inside")
        val p = plan()
        nc.putFile("t", "changed on the server")
        val r = sync(plan = p)
        assertEquals(listOf("t"), r.conflicts.map { it.path })
        assertEquals("changed on the server", nc.text("t")); assertTrue(nc.nodes.keys.none { it.contains("conflicted") })
        assertEquals("phone inside", text("t/inner.md"))
    }

    // ---- stopping part way ----

    @Test fun stoppingRightAfterTheRenameLeavesBothSafeAndTheNextRunFinishes() {
        synced()
        Thread.sleep(5)
        both("A\nl2\nl3\n", "B\nl2\nl3\n")
        val copy = copyName("n.md")
        // The whole of the first run, as if it stopped right after the rename.
        assertTrue(File(root, "n.md").renameTo(File(root, copy)))
        assertEquals("B\nl2\nl3\n", nc.text("n.md")); assertEquals("A\nl2\nl3\n", text(copy))
        val p = plan()
        assertTrue(Action.Upload(copy, 8, null) in p.actions, p.actions.toString())
        assertTrue(p.actions.any { it is Action.Download && it.path == "n.md" }, p.actions.toString())
        assertTrue(p.actions.none { it is Action.Conflict || it is Action.KeepBoth || it is Action.Merge })
        clean(sync(plan = p))
        assertEquals("B\nl2\nl3\n", text("n.md")); assertEquals("A\nl2\nl3\n", text(copy))
        assertEquals("B\nl2\nl3\n", nc.text("n.md")); assertEquals("A\nl2\nl3\n", nc.text(copy))
        assertSettled()
    }

    @Test fun stoppingRightAfterTheRenameOfANewOnBothFileDoesToo() {
        local("n.md", "mine", stamp); nc.putFile("n.md", "theirs, longer")
        val copy = copyName("n.md")
        assertTrue(File(root, "n.md").renameTo(File(root, copy)))
        val p = plan()
        assertTrue(p.actions.any { it is Action.Upload && it.path == copy }, p.actions.toString())
        assertTrue(p.actions.any { it is Action.Download && it.path == "n.md" }, p.actions.toString())
        clean(sync(plan = p))
        assertEquals("theirs, longer", text("n.md")); assertEquals("mine", nc.text(copy))
        assertSettled()
    }

    @Test fun aFailedCopyUploadAfterTheRenameIsFinishedByTheNextRun() {
        synced()
        Thread.sleep(5)
        both("A\nl2\nl3\n", "B\nl2\nl3\n")
        val inner = nc.server.dispatcher
        var failing = true
        nc.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (failing && request.method == "PUT" && request.requestUrl!!.encodedPath.contains("conflicted")) MockResponse().setResponseCode(500)
                else inner.dispatch(request)
        }
        val r = sync()
        assertEquals(1, r.failed.size)
        val copy = copyName("n.md")
        assertEquals("A\nl2\nl3\n", text(copy)); assertEquals("B\nl2\nl3\n", text("n.md"))   // the download still ran
        assertNull(nc.nodes[copy])
        failing = false
        clean(sync())
        assertEquals("A\nl2\nl3\n", nc.text(copy))
        assertSettled()
    }

    // ---- bases follow the records ----

    @Test fun baseIsRemovedOnDeleteAndMovedOnMove() {
        local("a.md", "A\n"); local("b.md", "B\n"); local("dir/c.md", "C\n"); local("d.md", "D\n")
        clean(sync())
        val recs = listOf("a.md", "b.md", "dir/c.md", "d.md").associateWith { store.record(it)!! }
        assertEquals(setOf("a.md", "b.md", "dir/c.md", "d.md"), bases.paths())
        // Phone deletes a.md; phone moves dir/ to dir2/; server renames b.md.
        File(root, "a.md").delete()
        Files.move(File(root, "dir").toPath(), File(root, "dir2").toPath())
        synchronized(nc) { nc.nodes["b2.md"] = nc.nodes.remove("b.md")!! }
        // Server deletes d.md.
        synchronized(nc) { nc.nodes.remove("d.md") }
        clean(sync())
        assertEquals(setOf("b2.md", "dir2/c.md"), bases.paths())
        assertEquals("C\n", baseOf("dir2/c.md")); assertEquals("B\n", baseOf("b2.md"))
        assertNull(bases.get(recs.getValue("a.md"))); assertNull(bases.get(recs.getValue("d.md")))
        assertNull(bases.get(recs.getValue("dir/c.md"))); assertNull(bases.get(recs.getValue("b.md")))
        assertSettled()
    }

    @Test fun baseIsReplacedAfterEachSyncAndDroppedWhenAFileStopsBeingText() {
        local("n.md", "one\n"); clean(sync())
        assertEquals("one\n", baseOf("n.md"))
        Thread.sleep(5); local("n.md", "two\n"); clean(sync())
        assertEquals("two\n", baseOf("n.md"))
        nc.putFile("n.md", "three\n"); clean(sync())
        assertEquals("three\n", baseOf("n.md"))
        // Now not text (a NUL byte): no base.
        Thread.sleep(5); File(root, "n.md").writeBytes(byteArrayOf(65, 0, 66)); clean(sync())
        assertNull(bases.get(store.record("n.md")!!)); assertEquals(emptySet(), bases.paths())
    }

    @Test fun adoptedFilesGetABaseOnlyWhenTheServerBytesMatch() {
        val a = local("same.md", "S\n"); nc.putFile("same.md", "S\n", mtime = a.lastModified())
        val b = local("lookalike.md", "X\n"); nc.putFile("lookalike.md", "Y\n", mtime = b.lastModified())   // same size and mtime, different bytes
        val r = sync()
        clean(r)
        assertEquals(setOf("same.md"), bases.paths())
        assertEquals("S\n", baseOf("same.md"))
    }

    @Test fun mergeKeepsWorkingAfterAFileBaseStoreRoundTrip() {
        val fileBases = FileBaseStore(File(tmp, "bases"))
        fun ex() = Executor(store, Transfers(nc.dav(), chunkingV2 = false, bulkUpload = true), root, trash, bases = fileBases, zone = ZoneOffset.UTC)
        local("n.md", "l1\nl2\nl3\n")
        assertTrue(ex().run(plan()).let { it.conflicts.isEmpty() && it.failed.isEmpty() })
        Thread.sleep(5)
        local("n.md", "L1\nl2\nl3\n"); nc.putFile("n.md", "l1\nl2\nL3\n")
        val r = ex().run(plan())
        assertEquals(listOf<Resolution>(Resolution.Merged("n.md")), r.resolved)
        assertEquals("L1\nl2\nL3\n", nc.text("n.md"))
        assertContentEquals("L1\nl2\nL3\n".toByteArray(), fileBases.get(store.record("n.md")!!))
    }
}
