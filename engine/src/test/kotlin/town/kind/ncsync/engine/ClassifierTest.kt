package town.kind.ncsync.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Small builders so each test reads as a picture of the two sides. */
internal object Fx {
    fun lf(path: String, mtime: Long = 1000, size: Long = 10, hash: String? = null) = LocalEntry(path, false, mtime, size, hash)
    fun ld(path: String) = LocalEntry(path, true)
    fun rf(path: String, id: Long, etag: String = "e$id", mtime: Long = 1000, size: Long = 10) = RemoteEntry(path, false, id, etag, mtime, size)
    fun rd(path: String, id: Long, etag: String = "d$id") = RemoteEntry(path, true, id, etag)
    fun recf(path: String, id: Long, etag: String = "e$id", mtime: Long = 1000, size: Long = 10, hash: String? = null) =
        FileRecord(path, false, id, etag, mtime, size, mtime, hash)
    fun recd(path: String, id: Long, etag: String = "d$id") = FileRecord(path, true, id, etag, 0, 0)

    fun classify(local: List<LocalEntry>, remote: List<RemoteEntry>, records: List<FileRecord>, ignore: IgnoreRules = IgnoreRules.NONE) =
        Classifier(ignore).classify(localSnapshot(local), remoteSnapshot(remote), records)

    fun Classification.at(path: String) = changes.filter { it.path == path && it !is Change.MovedLocal && it !is Change.MovedRemote }
    fun Classification.only(path: String) = at(path).single()
}

class ClassifierTest {
    private fun c(local: List<LocalEntry>, remote: List<RemoteEntry>, records: List<FileRecord>, ignore: IgnoreRules = IgnoreRules.NONE) =
        Fx.classify(local, remote, records, ignore)

    @Test fun unchanged() {
        val r = c(listOf(Fx.lf("a.md")), listOf(Fx.rf("a.md", 1)), listOf(Fx.recf("a.md", 1)))
        assertEquals(listOf<Change>(Change.Unchanged("a.md", false)), r.changes)
    }

    @Test fun localEditBySizeOrMtime() {
        val r1 = c(listOf(Fx.lf("a.md", size = 11)), listOf(Fx.rf("a.md", 1)), listOf(Fx.recf("a.md", 1)))
        assertTrue(r1.changes.single() is Change.LocalChanged)
        val r2 = c(listOf(Fx.lf("a.md", mtime = 2000)), listOf(Fx.rf("a.md", 1)), listOf(Fx.recf("a.md", 1)))
        assertTrue(r2.changes.single() is Change.LocalChanged)
    }

    @Test fun hashWinsOverMtimeWhenBothHaveOne() {
        // touched but not changed
        val r = c(listOf(Fx.lf("a.md", mtime = 5000, hash = "h")), listOf(Fx.rf("a.md", 1)), listOf(Fx.recf("a.md", 1, hash = "h")))
        assertTrue(r.changes.single() is Change.Unchanged)
    }

    @Test fun remoteEditByEtag() {
        val r = c(listOf(Fx.lf("a.md")), listOf(Fx.rf("a.md", 1, etag = "new")), listOf(Fx.recf("a.md", 1)))
        assertTrue(r.changes.single() is Change.RemoteChanged)
    }

    @Test fun replacedOnServerWithNewFileIdCountsAsRemoteChange() {
        val r = c(listOf(Fx.lf("a.md")), listOf(Fx.rf("a.md", 2)), listOf(Fx.recf("a.md", 1)))
        assertTrue(r.changes.single() is Change.RemoteChanged)
    }

    @Test fun bothChanged() {
        val r = c(listOf(Fx.lf("a.md", size = 99)), listOf(Fx.rf("a.md", 1, etag = "new")), listOf(Fx.recf("a.md", 1)))
        assertTrue(r.changes.single() is Change.BothChanged)
    }

    @Test fun newOnEachSide() {
        val r = c(listOf(Fx.lf("l.md")), listOf(Fx.rf("r.md", 2)), emptyList())
        with(Fx) {
            assertTrue(r.only("l.md") is Change.NewLocal)
            assertTrue(r.only("r.md") is Change.NewRemote)
        }
    }

    @Test fun newOnBothSidesSameOrDifferent() {
        // Server mtimes have second precision: 999 ms apart still counts as the same.
        val same = c(listOf(Fx.lf("a.md", mtime = 10_999)), listOf(Fx.rf("a.md", 1, mtime = 10_000)), emptyList())
        assertEquals(true, (same.changes.single() as Change.NewBoth).same)
        val diff = c(listOf(Fx.lf("a.md", size = 5)), listOf(Fx.rf("a.md", 1)), emptyList())
        assertEquals(false, (diff.changes.single() as Change.NewBoth).same)
    }

    @Test fun deletes() {
        val recs = listOf(Fx.recf("gone-here.md", 1), Fx.recf("gone-there.md", 2), Fx.recf("gone-both.md", 3))
        val r = c(listOf(Fx.lf("gone-there.md")), listOf(Fx.rf("gone-here.md", 1)), recs)
        with(Fx) {
            assertEquals(Change.DeletedLocal("gone-here.md", Fx.rf("gone-here.md", 1), recs[0], remoteChanged = false), r.only("gone-here.md"))
            assertEquals(false, (r.only("gone-there.md") as Change.DeletedRemote).localChanged)
            assertTrue(r.only("gone-both.md") is Change.DeletedBoth)
        }
    }

    @Test fun deletedHereButEditedThere() {
        val r = c(emptyList(), listOf(Fx.rf("a.md", 1, etag = "new")), listOf(Fx.recf("a.md", 1)))
        assertEquals(true, (r.changes.single() as Change.DeletedLocal).remoteChanged)
    }

    @Test fun remoteMoveOfAFileByFileId() {
        val r = c(
            listOf(Fx.lf("old/a.md"), Fx.ld("old"), Fx.ld("new")),
            listOf(Fx.rf("new/a.md", 1), Fx.rd("old", 10), Fx.rd("new", 11)),
            listOf(Fx.recf("old/a.md", 1), Fx.recd("old", 10), Fx.recd("new", 11)),
        )
        with(Fx) {
            assertEquals(Change.MovedRemote("old/a.md", "new/a.md", false), r.changes.first())
            assertTrue(r.only("new/a.md") is Change.Unchanged)
            assertTrue(r.at("old/a.md").isEmpty())
        }
    }

    @Test fun remoteMoveWhileEditedLocallyMovesThenUploads() {
        val r = c(
            listOf(Fx.lf("a.md", size = 50)),
            listOf(Fx.rf("b.md", 1)),
            listOf(Fx.recf("a.md", 1)),
        )
        with(Fx) {
            assertEquals(Change.MovedRemote("a.md", "b.md", false), r.changes.first())
            assertTrue(r.only("b.md") is Change.LocalChanged)
        }
    }

    @Test fun remoteFolderMoveIsOneMove() {
        val r = c(
            listOf(Fx.ld("x"), Fx.lf("x/1.md"), Fx.lf("x/2.md")),
            listOf(Fx.rd("y", 10), Fx.rf("y/1.md", 1), Fx.rf("y/2.md", 2)),
            listOf(Fx.recd("x", 10), Fx.recf("x/1.md", 1), Fx.recf("x/2.md", 2)),
        )
        val moves = r.changes.filterIsInstance<Change.MovedRemote>()
        assertEquals(listOf(Change.MovedRemote("x", "y", true)), moves)
        assertTrue(r.changes.filterNot { it is Change.MovedRemote }.all { it is Change.Unchanged })
    }

    @Test fun remoteMoveOfSomethingDeletedLocallyBecomesNew() {
        val r = c(emptyList(), listOf(Fx.rf("b.md", 1)), listOf(Fx.recf("a.md", 1)))
        with(Fx) { assertTrue(r.only("b.md") is Change.NewRemote) }
        assertTrue(r.changes.none { it is Change.MovedRemote || it is Change.DeletedLocal })
    }

    @Test fun localMoveByNameSizeMtime() {
        val r = c(
            listOf(Fx.ld("d"), Fx.lf("d/a.md", mtime = 7, size = 3)),
            listOf(Fx.rd("d", 10), Fx.rf("a.md", 1)),
            listOf(Fx.recd("d", 10), Fx.recf("a.md", 1, mtime = 7, size = 3)),
        )
        with(Fx) {
            assertEquals(Change.MovedLocal("a.md", "d/a.md", false), r.changes.first())
            assertTrue(r.only("d/a.md") is Change.Unchanged)
        }
    }

    @Test fun localMoveNotGuessedWhenAmbiguous() {
        // Two identical candidates: don't guess, treat as delete + new.
        val r = c(
            listOf(Fx.lf("p/a.md", mtime = 7, size = 3), Fx.lf("q/a.md", mtime = 7, size = 3)),
            listOf(Fx.rf("a.md", 1)),
            listOf(Fx.recf("a.md", 1, mtime = 7, size = 3)),
        )
        assertTrue(r.changes.none { it is Change.MovedLocal })
        with(Fx) { assertTrue(r.only("a.md") is Change.DeletedLocal) }
    }

    @Test fun localFolderRenameIsOneMove() {
        val r = c(
            listOf(Fx.ld("new"), Fx.lf("new/1.md", 1, 1), Fx.lf("new/sub/2.md", 2, 2), Fx.ld("new/sub")),
            listOf(Fx.rd("old", 10), Fx.rd("old/sub", 11), Fx.rf("old/1.md", 1), Fx.rf("old/sub/2.md", 2)),
            listOf(Fx.recd("old", 10), Fx.recd("old/sub", 11), Fx.recf("old/1.md", 1, mtime = 1, size = 1), Fx.recf("old/sub/2.md", 2, mtime = 2, size = 2)),
        )
        assertEquals(listOf(Change.MovedLocal("old", "new", true)), r.changes.filterIsInstance<Change.MovedLocal>())
        assertTrue(r.changes.filterNot { it is Change.MovedLocal }.all { it is Change.Unchanged }, r.changes.toString())
    }

    @Test fun typeConflict() {
        val r = c(listOf(Fx.ld("x")), listOf(Fx.rf("x", 1)), emptyList())
        assertTrue(r.changes.single() is Change.TypeConflict)
    }

    @Test fun ignoredPathsAreLeftOutAndReported() {
        val rules = IgnoreRules(listOf(IgnoreRule("cache/"), IgnoreRule("*.tmp")))
        val r = c(
            listOf(Fx.ld("cache"), Fx.lf("cache/x"), Fx.lf("a.tmp"), Fx.lf("keep.md")),
            listOf(Fx.rf("b.tmp", 5)),
            listOf(Fx.recf("old.tmp", 9)),
            rules,
        )
        assertEquals(listOf("keep.md"), r.changes.map { it.path })
        assertEquals(listOf("a.tmp", "b.tmp", "cache", "cache/x"), r.ignored.map { it.first })
    }

    /** Finding (c): a name the phone can't store is skipped and reported, not downloaded and failed every run. */
    @Test fun aServerNameThePhoneCantStoreIsSkippedAndReported() {
        val r = Classifier(cantStore = PhoneNames::problem).classify(
            localSnapshot(listOf(Fx.lf("keep.md"))),
            remoteSnapshot(listOf(Fx.rf("keep.md", 1), Fx.rf("a:b.md", 2), Fx.rd("x:y", 3), Fx.rf("x:y/in.md", 4))),
            listOf(Fx.recf("keep.md", 1)),
        )
        assertEquals(listOf<Change>(Change.Unchanged("keep.md", false)), r.changes)
        assertEquals(listOf("a:b.md", "x:y"), r.unstorable.map { it.first })
        assertEquals("the phone can't store \u201c:\u201d in a name; this name has it", r.unstorable.first().second)
    }

    /** A name the phone already holds (on the phone, or synced before) keeps syncing, deletes included. */
    @Test fun aNameThePhoneAlreadyHoldsIsNotSkipped() {
        val r = Classifier(cantStore = PhoneNames::problem).classify(
            localSnapshot(listOf(Fx.lf("q?.md", size = 11))),
            remoteSnapshot(listOf(Fx.rf("q?.md", 1), Fx.rf("gone?.md", 2))),
            listOf(Fx.recf("q?.md", 1), Fx.recf("gone?.md", 2)),
        )
        assertTrue(r.unstorable.isEmpty())
        assertTrue(r.changes.single { it.path == "q?.md" } is Change.LocalChanged)
        assertTrue(r.changes.single { it.path == "gone?.md" } is Change.DeletedLocal)
    }

    @Test fun phoneNames() {
        assertEquals(null, PhoneNames.problem("notes/plain name (1).md"))
        assertEquals("the phone can't store \u201c:\u201d in a name; the folder name \u201ca:b\u201d has it", PhoneNames.problem("a:b/c.md"))
        assertEquals("the phone can't store \u201c?\u201d, \u201c*\u201d in a name; this name has it", PhoneNames.problem("what?*.md"))
        assertEquals("the phone can't store a control character in a name; this name has it", PhoneNames.problem("tab\there\u0001.md"))
    }

    @Test fun recordedFolderWithChangedEtagIsStillUnchanged() {
        // Folder ETags change whenever anything inside changes; that's not a change to the folder.
        val r = c(listOf(Fx.ld("d")), listOf(Fx.rd("d", 10, etag = "moved-on")), listOf(Fx.recd("d", 10)))
        assertTrue(r.changes.single() is Change.Unchanged)
    }
}
