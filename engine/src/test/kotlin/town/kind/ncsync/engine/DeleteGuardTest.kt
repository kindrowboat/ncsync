package town.kind.ncsync.engine

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertIs

/** The mass-delete limits and the empty-side guard. */
class DeleteGuardTest {
    private lateinit var nc: FakeNextcloud
    private lateinit var tmp: File
    private lateinit var root: File
    private lateinit var trash: File
    private val store = InMemoryStateStore()
    private val engine = SyncEngine(store, IgnoreRules.NONE)

    @BeforeTest fun start() {
        nc = FakeNextcloud()
        tmp = Files.createTempDirectory("ncsync-guard").toFile()
        root = File(tmp, "pair").apply { mkdirs() }
        trash = File(tmp, "trash")
    }
    @AfterTest fun stop() { nc.close(); tmp.deleteRecursively() }

    private fun executor(limits: DeleteLimits = DeleteLimits()) =
        Executor(store, Transfers(nc.dav(), chunkingV2 = false, bulkUpload = true), root, trash, limits)
    private fun plan() = engine.plan(localSnapshot(LocalScanner.scan(root.toPath())), nc.snapshot())

    /** [n] files, f1..fn, synced to both sides. */
    private fun synced(n: Int) {
        for (i in 1..n) File(root, "f$i.md").writeText("x$i")
        val r = executor().run(plan())
        assertTrue(r.paused == null && r.failed.isEmpty() && r.conflicts.isEmpty(), r.toString())
    }
    private fun deleteLocal(n: Int) { for (i in 1..n) File(root, "f$i.md").delete() }
    private fun run(limits: DeleteLimits, allow: Boolean = false) = executor(limits).run(plan(), allowMassDelete = allow)
    private fun massDelete(r: RunReport) = r.paused as? RunPause.MassDelete

    // ---- count limit

    @Test fun countLimitAt() {
        synced(20); deleteLocal(6)
        val l = { n: Int -> DeleteLimits(maxFiles = n, maxShare = null) }
        assertNull(run(l(6)).paused)          
    }
    @Test fun countLimitOver() {
        synced(20); deleteLocal(6)
        val r = run(DeleteLimits(maxFiles = 5, maxShare = null))
        val p = assertNotNull(massDelete(r)); assertEquals(6, p.files); assertEquals(20, p.total)
        assertTrue(p.byCount && !p.byShare); assertTrue(r.done.isEmpty())
        assertNotNull(nc.nodes["f1.md"])
        assertEquals("This run would delete 6 files (more than 5). Nothing was done.", p.message)
    }
    @Test fun countLimitUnder() {
        synced(20); deleteLocal(6)
        assertNull(run(DeleteLimits(maxFiles = 7, maxShare = null)).paused)
    }

    // ---- share limit (a third of 30 is 10)

    @Test fun shareLimitOver() {
        synced(30); deleteLocal(11)
        val r = run(DeleteLimits(maxFiles = null))
        val p = assertNotNull(massDelete(r)); assertTrue(p.byShare && !p.byCount)
        assertEquals("This run would delete 11 files (more than a third of the 30 synced files). Nothing was done.", p.message)
        assertNotNull(nc.nodes["f1.md"])
    }
    @Test fun shareLimitAt() { synced(30); deleteLocal(10); assertNull(run(DeleteLimits(maxFiles = null)).paused) }
    @Test fun shareLimitUnder() { synced(30); deleteLocal(9); assertNull(run(DeleteLimits(maxFiles = null)).paused) }

    @Test fun shareIgnoredUnderShareFromFiles() {
        synced(2); deleteLocal(1)   // half of the files, but only one
        assertNull(run(DeleteLimits(maxFiles = null)).paused)
        // 9 of 12 is over a third but under 10 files.
    }
    @Test fun shareIgnoredJustUnderShareFromFiles() {
        synced(12); deleteLocal(9)
        val r = run(DeleteLimits(maxFiles = null, shareFromFiles = 9))
        assertTrue(massDelete(r)!!.byShare)
        assertNull(run(DeleteLimits(maxFiles = null)).paused)
    }

    // ---- limits off, together, override

    @Test fun eachLimitOffIndependently() {
        synced(30); deleteLocal(25)
        assertTrue(massDelete(run(DeleteLimits(maxFiles = 10, maxShare = null)))!!.byCount)
        assertTrue(massDelete(run(DeleteLimits(maxFiles = null)))!!.byShare)
        assertNull(run(DeleteLimits(maxFiles = null, maxShare = null)).paused)
        assertNull(nc.nodes["f1.md"])
    }
    @Test fun eitherLimitTriggers() {
        synced(30); deleteLocal(11)
        val both = massDelete(run(DeleteLimits(maxFiles = 5)))!!
        assertTrue(both.byCount && both.byShare)
        assertEquals("This run would delete 11 files (more than 5, and more than a third of the 30 synced files). Nothing was done.", both.message)
    }
    @Test fun onlyTheCountTrips() {
        synced(30); deleteLocal(4)
        val p = massDelete(run(DeleteLimits(maxFiles = 3)))!!
        assertTrue(p.byCount && !p.byShare)
    }

    @Test fun deletesOnBothSidesCountTogether() {
        synced(20)
        for (i in 1..3) File(root, "f$i.md").delete()
        for (i in 4..6) nc.nodes.remove("f$i.md")
        val p = massDelete(run(DeleteLimits(maxFiles = 5, maxShare = null)))!!
        assertEquals(6, p.files)
    }

    @Test fun allowMassDeleteOverrides() {
        synced(20); deleteLocal(6)
        val r = run(DeleteLimits(maxFiles = 5), allow = true)
        assertNull(r.paused); assertNull(nc.nodes["f1.md"])
    }

    // ---- empty-side guard

    @Test fun emptyPhoneFolderPauses() {
        synced(5)
        deleteLocal(5)
        val r = executor().run(plan())
        assertEquals(RunPause.EmptySide(Side.LOCAL, missing = false, files = 5), r.paused)
        assertEquals("The phone folder is empty but 5 files were synced. Nothing was done.", r.paused!!.message)
        assertTrue(r.done.isEmpty()); assertEquals("x1", nc.text("f1.md"))
        assertEquals(5, store.allRecords().size)
    }
    @Test fun aPhoneFolderHoldingOnlyIgnoredFilesCountsAsEmpty() {
        val ignoring = SyncEngine(store, IgnoreRules(listOf(IgnoreRule("*.tmp"), IgnoreRule(".trash/"))))
        synced(3)
        deleteLocal(3)
        File(root, "left.tmp").writeText("t"); File(root, ".trash").mkdirs()
        val r = executor().run(ignoring.plan(localSnapshot(LocalScanner.scan(root.toPath())), nc.snapshot()))
        assertEquals(RunPause.EmptySide(Side.LOCAL, missing = false, files = 3), r.paused)
        assertEquals("x1", nc.text("f1.md"))
    }
    @Test fun emptyPhoneFolderPausesEvenWithoutDeletes() {
        synced(1)
        // Plan from an empty phone, with the server holding a new file as well.
        deleteLocal(1); nc.putFile("new.md", "n")
        assertIs<RunPause.EmptySide>(executor().run(plan()).paused)
    }
    @Test fun missingPhoneRootPauses() {
        synced(3)
        val p = plan()
        root.deleteRecursively()
        val r = executor().run(p)
        assertEquals(RunPause.EmptySide(Side.LOCAL, missing = true, files = 3), r.paused)
        assertEquals("The phone folder is missing but 3 files were synced. Nothing was done.", r.paused!!.message)
        assertEquals("x1", nc.text("f1.md"))
    }
    @Test fun missingServerRootPauses() {
        synced(3)
        val p = engine.plan(localSnapshot(LocalScanner.scan(root.toPath())), remoteSnapshot(emptyList()), remoteRootMissing = true)
        assertEquals(RunPause.EmptySide(Side.REMOTE, missing = true, files = 3), executor().run(p).paused)
        assertTrue(File(root, "f1.md").exists())
    }
    @Test fun emptyServerFolderPauses() {
        synced(4)
        nc.nodes.keys.toList().forEach { nc.nodes.remove(it) }
        val r = executor().run(plan())
        assertEquals(RunPause.EmptySide(Side.REMOTE, missing = false, files = 4), r.paused)
        assertEquals("The server folder is empty but 4 files were synced. Nothing was done.", r.paused!!.message)
        assertEquals("x1", File(root, "f1.md").readText()); assertTrue(r.done.isEmpty())
    }
    @Test fun firstSyncWithAnEmptySideDoesNotPause() {
        File(root, "a.md").writeText("A")           // server is empty
        assertNull(executor().run(plan()).paused)
        assertEquals("A", nc.text("a.md"))
    }
    @Test fun firstSyncWithBothEmptyDoesNotPause() { assertNull(executor().run(plan()).paused) }
    @Test fun bothSidesNonEmptyDoesNotPause() { synced(3); File(root, "g.md").writeText("g"); assertNull(executor().run(plan()).paused) }

    @Test fun allowEmptySideOverridesOnlyItself() {
        synced(20)
        deleteLocal(20)
        val p = plan()
        assertIs<RunPause.EmptySide>(executor().run(p).paused)
        // Past the empty-side guard, the mass delete still pauses.
        val r = executor().run(p, allowEmptySide = true)
        assertIs<RunPause.MassDelete>(r.paused)
        assertNotNull(nc.nodes["f1.md"])
        // And allowMassDelete alone doesn't pass the empty-side guard.
        assertIs<RunPause.EmptySide>(executor().run(p, allowMassDelete = true).paused)
        val ok = executor().run(p, allowMassDelete = true, allowEmptySide = true)
        assertNull(ok.paused); assertNull(nc.nodes["f1.md"])
    }
}
