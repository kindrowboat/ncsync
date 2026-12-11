package town.kind.ncsync.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** Change notes (for the ignore picker) aren't kept while a pair is still on its first sync, even a resumed one. */
class FirstSyncNotesTest {
    private fun rec(p: String, id: Long) = FileRecord(p, false, id, "e$id", 1000, 10)
    private fun loc(p: String) = LocalEntry(p, false, 1000, 10)
    private fun rem(p: String, id: Long, etag: String = "e$id") = RemoteEntry(p, false, id, etag, 1000, 10)

    private fun notes(store: InMemoryStateStore) = store.changeCounts(0).sumOf { it.count }

    @Test fun resumedFirstSyncNotesNothing() {
        // The first part of a first sync recorded 2 files; the rest (5 more on the server) comes down now.
        val store = InMemoryStateStore()
        store.put(rec("a.md", 1)); store.put(rec("b.md", 2))
        val local = localSnapshot(listOf(loc("a.md"), loc("b.md")))
        val remote = remoteSnapshot(listOf(rem("a.md", 1), rem("b.md", 2)) + (3L..7L).map { rem("n$it.md", it) })
        SyncEngine(store, IgnoreRules.NONE).plan(local, remote)
        assertEquals(0, notes(store))
    }

    @Test fun settledPairNotesNewAndChangedFiles() {
        val store = InMemoryStateStore()
        (1L..5L).forEach { store.put(rec("f$it.md", it)) }
        val local = localSnapshot((1L..5L).map { loc("f$it.md") })
        // f1 edited on the server, and one new file there.
        val remote = remoteSnapshot((1L..5L).map { rem("f$it.md", it, if (it == 1L) "changed" else "e$it") } + rem("new.md", 9))
        SyncEngine(store, IgnoreRules.NONE).plan(local, remote)
        assertEquals(2, notes(store))
    }
}
