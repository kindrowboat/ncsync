package town.kind.ncsync.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlannerTest {
    private fun plan(local: List<LocalEntry>, remote: List<RemoteEntry>, records: List<FileRecord>) =
        Planner.plan(Fx.classify(local, remote, records))

    @Test fun firstSyncOfTwoDifferentFolders() {
        val p = plan(
            listOf(Fx.ld("notes"), Fx.lf("notes/a.md", size = 100)),
            listOf(Fx.rd("pics", 1), Fx.rf("pics/b.jpg", 2, size = 5000)),
            emptyList(),
        )
        assertEquals(
            listOf(
                Action.MkdirRemote("notes"), Action.MkdirLocal("pics"),
                Action.Upload("notes/a.md", 100, null), Action.Download("pics/b.jpg", 5000),
            ),
            p.actions,
        )
    }

    @Test fun summaryCountsUnchangedAsInSync() {
        val p = plan(
            listOf(Fx.ld("d"), Fx.lf("d/a.md")),
            listOf(Fx.rd("d", 1), Fx.rf("d/a.md", 2)),
            listOf(Fx.recd("d", 1), Fx.recf("d/a.md", 2)),
        )
        assertTrue(p.actions.isEmpty(), p.actions.toString())
        assertTrue(DryRun.summary(p).endsWith("2 already in sync"), DryRun.summary(p))
    }

    @Test fun summaryAfterARunCountsWhatWasResolved() {
        // Seen on the phone: a planned merge that became a kept-both copy was counted as a merge.
        val p = plan(listOf(Fx.lf("a.md")), listOf(Fx.rf("a.md", 2)), listOf(Fx.recf("a.md", 2)))
        val resolved = listOf(Resolution.Merged("m.md"), Resolution.KeptBoth("k.md", "k (conflicted copy).md", Side.LOCAL), Resolution.Same("s.md"))
        val s = DryRun.summary(p, resolved)
        assertTrue("1 merge(s), 1 kept both," in s, s)
        assertTrue(s.endsWith("2 already in sync"), s)
        assertTrue("merge(s) to try" in DryRun.summary(p), DryRun.summary(p))
    }

    @Test fun uploadsCarryTheRecordedEtag() {
        val p = plan(listOf(Fx.lf("a.md", size = 20)), listOf(Fx.rf("a.md", 1, etag = "E")), listOf(Fx.recf("a.md", 1, etag = "E")))
        assertEquals(listOf<Action>(Action.Upload("a.md", 20, "E")), p.actions)
    }

    @Test fun sameRenameOnBothSidesIsAdoptedAndFolderDeleteCollapses() {
        // Both sides renamed old.md to new.md; the phone deleted folder "gone".
        val p = plan(
            listOf(Fx.lf("new.md")),
            listOf(Fx.rf("new.md", 1), Fx.rd("gone", 10), Fx.rf("gone/x", 11), Fx.rf("gone/y", 12)),
            listOf(Fx.recf("old.md", 1), Fx.recd("gone", 10), Fx.recf("gone/x", 11), Fx.recf("gone/y", 12)),
        )
        assertEquals(listOf(Action.DeleteRemote("gone", true, null), Action.Adopt("new.md")), p.actions)
    }

    @Test fun movesComeBeforeTransfers() {
        val p = plan(listOf(Fx.lf("a.md", size = 50)), listOf(Fx.rf("b.md", 1)), listOf(Fx.recf("a.md", 1)))
        assertEquals(listOf(Action.MoveLocal("a.md", "b.md"), Action.Upload("b.md", 50, "e1")), p.actions)
    }

    @Test fun deletedFolderWithAnEditInsideIsKept() {
        // Phone deleted folder d; meanwhile d/b.md changed on the server.
        val p = plan(
            emptyList(),
            listOf(Fx.rd("d", 10), Fx.rf("d/a.md", 1), Fx.rf("d/b.md", 2, etag = "changed")),
            listOf(Fx.recd("d", 10), Fx.recf("d/a.md", 1), Fx.recf("d/b.md", 2)),
        )
        assertTrue(Action.Download("d/b.md", 10) in p.actions)
        assertTrue(Action.MkdirLocal("d") in p.actions)
        assertTrue(Action.DeleteRemote("d/a.md", false, "e1") in p.actions)
        assertTrue(p.actions.none { it is Action.DeleteRemote && it.path == "d" })
    }

    @Test fun conflictsAndAdoptions() {
        val p = plan(
            listOf(Fx.lf("both.md", size = 1), Fx.lf("same.md"), Fx.lf("diff.md", size = 3)),
            listOf(Fx.rf("both.md", 1, etag = "x"), Fx.rf("same.md", 2), Fx.rf("diff.md", 3)),
            listOf(Fx.recf("both.md", 1)),
        )
        assertEquals(3, p.actions.size)
        val merge = p.actions[0] as Action.Merge
        assertEquals("both.md", merge.path); assertEquals("x", merge.remote.etag); assertEquals("e1", merge.record.etag)
        val keep = p.actions[1] as Action.KeepBoth
        assertEquals("diff.md", keep.path); assertEquals(Side.LOCAL, keep.rename)
        assertEquals(Action.Adopt("same.md"), p.actions[2])
        assertTrue(p.conflicts.isEmpty())
        val dry = DryRun.format(p)
        assertTrue("merge (1):" in dry && "keep both (1):" in dry, dry)
    }

    @Test fun fileAgainstFolderKeepsTheFilesSideAsTheCopy() {
        val p = plan(
            listOf(Fx.lf("a"), Fx.ld("b"), Fx.lf("b/x")),
            listOf(Fx.rd("a", 1), Fx.rf("b", 2)),
            emptyList(),
        )
        val keeps = p.actions.filterIsInstance<Action.KeepBoth>().associateBy { it.path }
        assertEquals(Side.LOCAL, keeps.getValue("a").rename)
        assertEquals(Side.REMOTE, keeps.getValue("b").rename)
    }

    @Test fun aTypeChangeWithOneSideMissingIsOnlyReported() {
        // Recorded as a file; now a folder on the phone and gone from the server.
        val p = plan(listOf(Fx.ld("x")), emptyList(), listOf(Fx.recf("x", 1)))
        assertEquals(listOf<Action>(Action.Conflict("x", "a file on one side, a folder on the other")), p.actions)
    }

    @Test fun dryRunPrintsEverySection() {
        val p = plan(
            listOf(Fx.lf("up.md", size = 2048), Fx.lf("a.tmp")),
            listOf(Fx.rf("down.md", 1, size = 3 * 1024 * 1024)),
            emptyList(),
        )
        val text = DryRun.format(p)
        assertTrue(text.startsWith("Dry run: nothing will be changed."))
        assertTrue("2 upload(s) (2.0 KB), 1 download(s) (3.0 MB)" in text, text)
        assertTrue("upload (2):" in text && "  up.md  (2.0 KB, new)" in text, text)
    }

    @Test fun dryRunSaysWhyADeletedFileGoesBackUp() {
        // Deleted on the server, edited on the phone: uploaded again, but not "new".
        val p = plan(listOf(Fx.lf("kept.md", mtime = 2000)), emptyList(), listOf(Fx.recf("kept.md", 1)))
        assertEquals(listOf(Action.Upload("kept.md", 10, null)), p.actions)
        assertTrue("  kept.md  (10 B, deleted on the server but changed on the phone)" in DryRun.format(p), DryRun.format(p))
    }

    @Test fun nothingToDo() {
        val p = plan(listOf(Fx.lf("a.md")), listOf(Fx.rf("a.md", 1)), listOf(Fx.recf("a.md", 1)))
        assertTrue(p.isEmpty)
    }
}
