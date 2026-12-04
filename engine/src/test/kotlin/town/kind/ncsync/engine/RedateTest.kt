package town.kind.ncsync.engine

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Finding (f): Android's shared storage sometimes gives a file renamed over an existing one the replaced file's
 * mtime back, a few seconds after the app recorded the right one. Here the revert is done by hand after a run.
 */
class RedateTest {
    private lateinit var nc: FakeNextcloud
    private lateinit var tmp: File
    private lateinit var root: File
    private lateinit var trash: File
    private val store = InMemoryStateStore()
    private val bases = InMemoryBaseStore()
    private lateinit var engine: SyncEngine

    @BeforeTest fun start() {
        nc = FakeNextcloud()
        tmp = Files.createTempDirectory("ncsync-redate").toFile()
        root = File(tmp, "pair").apply { mkdirs() }
        trash = File(tmp, "trash")
        engine = SyncEngine(store, IgnoreRules.NONE, localRoot = root, bases = bases)
    }
    @AfterTest fun stop() { nc.close(); tmp.deleteRecursively() }

    private val old = 1_764_496_000_000L // 2025-11-30
    private fun file(rel: String) = File(root, rel)
    private fun plan() = engine.plan(localSnapshot(LocalScanner.scan(root.toPath())), nc.snapshot())
    private fun sync(p: Plan = plan()) = Executor(store, Transfers(nc.dav(), chunkingV2 = false, bulkUpload = true), root, trash,
        clock = { 1_764_324_000_000 }, bases = bases).run(p).also {
        assertTrue(it.conflicts.isEmpty() && it.failed.isEmpty() && it.resolved.isEmpty(), it.toString())
    }

    /** a.md synced, then edited on the server and downloaded over the phone's copy; then the date goes back. */
    private fun downloadedThenReverted(): Long {
        file("a.md").writeText("v1 1234"); file("a.md").setLastModified(old)
        nc.putFile("a.md", "v1 1234", mtime = old)
        sync()
        nc.putFile("a.md", "v2 5678", mtime = old + 86_400_000)
        sync()
        assertEquals("v2 5678", file("a.md").readText())
        val rec = store.record("a.md")!!
        assertEquals(Hashes.sha256("v2 5678".toByteArray()), rec.hash)
        assertTrue(file("a.md").setLastModified(old))
        return rec.localMtime
    }

    @Test fun downloadRecordsTheHash() {
        nc.putFile("new.md", "hello")
        sync()
        assertEquals(Hashes.sha256("hello".toByteArray()), store.record("new.md")!!.hash)
    }

    @Test fun aRevertedDateIsNotAnEdit() {
        downloadedThenReverted()
        val p = plan()
        assertTrue(p.isEmpty, DryRun.format(p))
        assertEquals(listOf("a.md"), p.redated)
        assertEquals(old, store.record("a.md")!!.localMtime)
        // The base moved to the new record, so a later merge still has it.
        assertNotNull(bases.get(store.record("a.md")!!))
        assertTrue(plan().let { it.isEmpty && it.redated.isEmpty() })
    }

    /** Run 87: the server changed too. Before the fix this kept both and uploaded a false conflicted copy. */
    @Test fun aRevertedDateWithAServerEditJustDownloads() {
        downloadedThenReverted()
        nc.putFile("a.md", "v3 9999-longer", mtime = old + 2 * 86_400_000)
        val p = plan()
        assertEquals(listOf(Action.Download("a.md", 14)), p.actions, DryRun.format(p))
        sync(p)
        assertEquals("v3 9999-longer", file("a.md").readText())
        assertEquals(listOf("a.md"), nc.nodes.keys.filter { it.isNotEmpty() })
    }

    @Test fun aRealEditOfTheSameSizeStillGoesUp() {
        downloadedThenReverted()
        file("a.md").writeText("v2 XXXX"); file("a.md").setLastModified(old + 5000)
        val p = plan()
        assertTrue(p.redated.isEmpty())
        assertEquals(listOf("a.md"), p.actions.filterIsInstance<Action.Upload>().map { it.path }, DryRun.format(p))
    }

    /** Records from before the fix have no hash; a text file's saved base vouches for its content instead. */
    @Test fun anOldRecordIsCheckedAgainstItsBase() {
        val stamp = downloadedThenReverted()
        val rec = store.record("a.md")!!.copy(hash = null)
        store.put(rec)
        assertEquals(stamp, rec.localMtime)
        val p = plan()
        assertTrue(p.isEmpty, DryRun.format(p))
        assertEquals(listOf("a.md"), p.redated)
    }

    @Test fun noHashAndNoBaseStaysAnEdit() {
        downloadedThenReverted()
        store.put(store.record("a.md")!!.copy(hash = null))
        bases.remove("a.md")
        val p = plan()
        assertTrue(p.redated.isEmpty())
        assertEquals(listOf("a.md"), p.actions.filterIsInstance<Action.Upload>().map { it.path })
    }
}
