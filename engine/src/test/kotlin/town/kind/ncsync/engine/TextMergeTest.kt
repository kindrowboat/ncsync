package town.kind.ncsync.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TextMergeTest {
    private fun merged(base: String, local: String, remote: String): String {
        val r = TextMerge.merge(base, local, remote)
        assertIs<MergeResult.Merged>(r, "expected Merged, got $r")
        return r.text
    }

    private fun conflict(base: String, local: String, remote: String) {
        val r = TextMerge.merge(base, local, remote)
        assertIs<MergeResult.Conflict>(r, "expected Conflict, got $r")
    }

    @Test fun emptyBaseBothAddConflicts() = conflict("", "mine\n", "theirs\n")

    @Test fun emptyBaseOneSideAddsMerges() {
        assertEquals("mine\n", merged("", "mine\n", ""))
        assertEquals("theirs\n", merged("", "", "theirs\n"))
    }

    @Test fun startOnOneSideEndOnTheOther() {
        val base = "a\nb\nc\nd\ne\n"
        assertEquals("A\nb\nc\nd\nE\n", merged(base, "A\nb\nc\nd\ne\n", "a\nb\nc\nd\nE\n"))
        assertEquals("A\nb\nc\nd\nE\n", merged(base, "a\nb\nc\nd\nE\n", "A\nb\nc\nd\ne\n"))
    }

    @Test fun sameLineEditedDifferentlyConflicts() =
        conflict("a\nb\nc\n", "a\nB1\nc\n", "a\nB2\nc\n")

    @Test fun conflictReasonNamesTheLine() {
        val r = TextMerge.merge("a\nb\nc\n", "a\nB1\nc\n", "a\nB2\nc\n")
        assertEquals(MergeResult.Conflict("edits overlap at line 2"), r)
    }

    @Test fun identicalEditsTakenOnce() {
        val base = "a\nb\nc\nd\n"
        assertEquals("a\nB\nc\nD\n", merged(base, "a\nB\nc\nd\n", "a\nB\nc\nD\n"))
    }

    @Test fun identicalFilesAreSame() {
        assertEquals(MergeResult.Same("x\ny\n"), TextMerge.merge("a\n", "x\ny\n", "x\ny\n"))
        assertEquals(MergeResult.Same(""), TextMerge.merge("a\n", "", ""))
    }

    @Test fun identicalInsertionsAtSamePointTakenOnce() =
        // remote also appended c; the shared insertion must appear once
        assertEquals("a\nnew\nb\nc\n", merged("a\nb\n", "a\nnew\nb\n", "a\nnew\nb\nc\n"))

    @Test fun missingFinalNewlineKeptWhenUntouched() =
        assertEquals("A\nb\nc\nd", merged("a\nb\nc", "A\nb\nc", "a\nb\nc\nd").let { it })

    @Test fun adjacentDifferentLinesMerge() =
        assertEquals("a\nB\nC\nd\n", merged("a\nb\nc\nd\n", "a\nB\nc\nd\n", "a\nb\nC\nd\n"))

    @Test fun insertionsAtSamePointConflict() =
        conflict("a\nb\n", "a\nx\nb\n", "a\ny\nb\n")

    @Test fun insertionNextToEditConflicts() =
        conflict("a\nb\nc\n", "a\nx\nb\nc\n", "a\nB\nc\n")

    @Test fun deleteVersusEditConflicts() =
        conflict("a\nb\nc\n", "a\nc\n", "a\nB\nc\n")

    @Test fun deleteBlockAndEditElsewhereMerge() {
        val base = "a\nb\nc\nd\ne\nf\n"
        assertEquals("a\nd\nE\nf\n", merged(base, "a\nd\ne\nf\n", "a\nb\nc\nd\nE\nf\n"))
    }

    @Test fun crlfFileKeepsUntouchedEndings() {
        val base = "one\r\ntwo\r\nthree\r\nfour\r\n"
        val local = "ONE\r\ntwo\r\nthree\r\nfour\r\n"
        // local: line 1 edited, still CRLF. remote: line 4 edited with an LF ending.
        val remote = "one\r\ntwo\r\nthree\nFOUR\n"
        assertEquals("ONE\r\ntwo\r\nthree\nFOUR\n", merged(base, local, remote))
    }

    @Test fun crlfToLfWholeFileVersusEditConflicts() {
        val base = "a\r\nb\r\nc\r\n"
        conflict(base, "a\nb\nc\n", "a\r\nb\r\nC\r\n")
    }

    @Test fun appendAfterUnterminatedLastLineVersusEditOfThatLineConflicts() =
        conflict("a\nb", "a\nb\nc", "a\nB")

    @Test fun appendAfterUnterminatedLastLineWithEditOfLineOneMerges() =
        assertEquals("A\nb\nc", merged("a\nb", "a\nb\nc", "A\nb"))

    @Test fun unicodeAndEmoji() {
        val base = "héllo 🌍\nнормально\n日本語\n"
        assertEquals(
            "héllo 🌍!\nнормально\n日本語です\n",
            merged(base, "héllo 🌍!\nнормально\n日本語\n", "héllo 🌍\nнормально\n日本語です\n"),
        )
    }

    @Test fun interleavedHunksOnBothSides() {
        val base = (1..10).joinToString("") { "l$it\n" }
        val local = "L1\nl2\nl3\nl4\nL5\nl6\nl7\nl8\nl9\nl10\nlocal-end\n"
        val remote = "l1\nl2\nR3\nl4\nl5\nl6\nR7\nl8\nl9\nl10\n"
        assertEquals(
            "L1\nl2\nR3\nl4\nL5\nl6\nR7\nl8\nl9\nl10\nlocal-end\n",
            merged(base, local, remote),
        )
    }

    @Test fun oneBigHunkOverlapsSeveralSmallOnesConflicts() =
        conflict("a\nb\nc\nd\ne\n", "a\nX\nd\ne\n", "a\nB\nC\nd\ne\n")

    @Test fun trailingSharedInsertionAndOtherEditMerge() =
        assertEquals("A\nb\nz\n", merged("a\nb\n", "A\nb\n", "a\nb\nz\n"))

    // isMergeable

    private fun text(n: Int) = ByteArray(n) { 'a'.code.toByte() }

    @Test fun mdOkAnyCase() {
        assertTrue(TextMerge.isMergeable("notes.md", "hi".toByteArray()))
        assertTrue(TextMerge.isMergeable("NOTES.MD", "hi".toByteArray()))
        assertTrue(TextMerge.isMergeable("dir/sub.v2/a.txt", "hi".toByteArray()))
    }

    @Test fun nonTextExtensionsAreNot() {
        assertFalse(TextMerge.isMergeable("pic.png", "hi".toByteArray()))
        assertFalse(TextMerge.isMergeable("README", "hi".toByteArray()))
        assertFalse(TextMerge.isMergeable("dir.md/file", "hi".toByteArray()))
    }

    @Test fun nulByteIsNot() =
        assertFalse(TextMerge.isMergeable("a.md", byteArrayOf(104, 0, 105)))

    @Test fun invalidUtf8IsNot() {
        assertFalse(TextMerge.isMergeable("a.md", byteArrayOf(0xC3.toByte(), 0x28)))
        assertFalse(TextMerge.isMergeable("a.md", byteArrayOf(0xFF.toByte())))
    }

    @Test fun validUtf8Multibyte() =
        assertTrue(TextMerge.isMergeable("a.md", "日本語 🌍".toByteArray(Charsets.UTF_8)))

    @Test fun sizeLimit() {
        assertEquals(1_048_576, TextMerge.MAX_BYTES)
        assertTrue(TextMerge.isMergeable("a.txt", text(TextMerge.MAX_BYTES)))
        assertFalse(TextMerge.isMergeable("a.txt", text(TextMerge.MAX_BYTES + 1)))
    }
}
