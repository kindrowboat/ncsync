package town.kind.ncsync.engine

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BaseStoreTest {
    private lateinit var dir: File
    @BeforeTest fun start() { dir = Files.createTempDirectory("ncsync-base").toFile() }
    @AfterTest fun stop() { dir.deleteRecursively() }

    private val rec = FileRecord("notes/a.md", false, 7, "etag1", localMtime = 5000, localSize = 3)
    private val bytes = "abc".toByteArray()

    private fun stores(): List<BaseStore> = listOf(InMemoryBaseStore(), FileBaseStore(File(dir, "bases")))

    @Test fun aBaseComesBackForTheSameRecord() = stores().forEach { s ->
        s.put(rec, bytes)
        assertContentEquals(bytes, s.get(rec))
        // Fields that aren't part of the fingerprint don't matter.
        assertContentEquals(bytes, s.get(rec.copy(remoteMtime = 99, hash = "h")))
    }

    @Test fun aBaseIsIgnoredWhenAnyPartOfTheFingerprintDiffers() = stores().forEach { s ->
        s.put(rec, bytes)
        assertNull(s.get(rec.copy(etag = "etag2")), "etag")
        assertNull(s.get(rec.copy(fileId = 8)), "file id")
        assertNull(s.get(rec.copy(localSize = 4)), "size")
        assertNull(s.get(rec.copy(localMtime = 5001)), "mtime")
        assertNull(s.get(rec.copy(path = "other.md")), "path")
        assertContentEquals(bytes, s.get(rec))
    }

    @Test fun putReplacesAndRemoveRemoves() = stores().forEach { s ->
        s.put(rec, bytes)
        val newer = rec.copy(etag = "etag2", localSize = 4)
        s.put(newer, "abcd".toByteArray())
        assertNull(s.get(rec)); assertContentEquals("abcd".toByteArray(), s.get(newer))
        s.remove(rec.path)
        assertNull(s.get(newer))
        s.remove("never-there.md")
    }

    @Test fun moveCarriesAValidBaseAndRestampsIt() = stores().forEach { s ->
        s.put(rec, bytes)
        val moved = rec.copy(path = "new/a.md")
        s.move(rec.path, moved.path, rec, moved)
        assertNull(s.get(rec)); assertContentEquals(bytes, s.get(moved))
    }

    @Test fun moveNeverCarriesAStaleBase() = stores().forEach { s ->
        s.put(rec.copy(etag = "old"), bytes)
        val moved = rec.copy(path = "new/a.md")
        s.move(rec.path, moved.path, rec, moved)
        assertNull(s.get(moved)); assertNull(s.get(rec.copy(etag = "old")))
    }

    @Test fun moveOverAnExistingBaseDropsIt() = stores().forEach { s ->
        val target = rec.copy(path = "b.md")
        s.put(target, "old target".toByteArray())
        s.move(rec.path, target.path, rec, target)   // nothing at the source
        assertNull(s.get(target))
    }

    @Test fun fileStoreSurvivesANewInstanceAndLeavesNoTempFiles() {
        val d = File(dir, "bases")
        FileBaseStore(d).put(rec, bytes)
        assertContentEquals(bytes, FileBaseStore(d).get(rec))
        assertEquals(1, d.listFiles()!!.size)
        // Named by a hash, not by the path.
        assertTrue(d.listFiles()!!.single().name.matches(Regex("[0-9a-f]{64}")))
    }

    @Test fun aDamagedFileCountsAsNoBase() {
        val d = File(dir, "bases"); val s = FileBaseStore(d)
        s.put(rec, bytes)
        d.listFiles()!!.single().writeBytes("garbage".toByteArray())
        assertNull(s.get(rec))
    }

    @Test fun aFileWithAnotherPathsHeaderIsNotUsed() {
        // As after a hash collision: the bytes of "other.md" sitting under the name for "notes/a.md".
        val d = File(dir, "bases"); val s = FileBaseStore(d)
        val other = rec.copy(path = "other.md")
        s.put(other, bytes)
        val otherFile = d.listFiles()!!.single()
        s.put(rec, bytes)
        val recFile = d.listFiles()!!.first { it != otherFile }
        otherFile.copyTo(recFile, overwrite = true)
        assertNull(s.get(rec))
        assertNotNull(s.get(other))
    }

    @Test fun emptyBytesAreAValidBase() = stores().forEach { s ->
        s.put(rec.copy(localSize = 0), ByteArray(0))
        assertContentEquals(ByteArray(0), s.get(rec.copy(localSize = 0)))
    }
}
