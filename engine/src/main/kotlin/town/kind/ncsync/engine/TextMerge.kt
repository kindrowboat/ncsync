package town.kind.ncsync.engine

import com.github.difflib.DiffUtils
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** What a three-way text merge came to. Never contains conflict markers. */
sealed class MergeResult {
    /** The edits touched different lines; [text] holds both. */
    data class Merged(val text: String) : MergeResult()
    /** Both sides already hold this exact text. */
    data class Same(val text: String) : MergeResult()
    /** The edits overlap or can't be ordered safely; the caller keeps both versions. */
    data class Conflict(val reason: String) : MergeResult()
}

/**
 * A line-based three-way merge (diff3) of text files. Pure: no I/O.
 *
 * Lines keep their own terminator ("\n", "\r\n", or none on a final line), so
 * line endings are never normalised: a line nobody edited comes out byte for
 * byte as it went in. A file whose last line has no newline therefore has a
 * last line that differs from the same line with one.
 *
 * java-diff-utils finds each side's changes against the base; the combining
 * step is ours. Two changes conflict when they share a base line, or when they
 * meet at the same point and at least one is a pure insertion (we can't know
 * which should come first). Two changes that are only next to each other merge.
 * Changes that are identical on both sides are taken once. When in doubt it
 * says Conflict: a wrong merge loses someone's writing, a conflict loses nothing.
 */
object TextMerge {
    /** The largest file we'll try to merge, in bytes. */
    const val MAX_BYTES = 1_048_576

    private val TEXT_EXTENSIONS = setOf(
        "md", "markdown", "txt", "text", "org", "csv", "tsv", "json", "yaml", "yml",
        "toml", "xml", "html", "htm", "css", "js", "ts", "kt", "java", "py", "sh",
        "tex", "bib", "ini", "conf", "log", "rst", "adoc", "fountain", "canvas",
    )

    /** One side's change to the base: base lines [start, end) become [lines]. */
    private class Hunk(val side: Int, val start: Int, val end: Int, val lines: List<String>) {
        val isInsertion get() = start == end
    }

    fun merge(base: String, local: String, remote: String): MergeResult {
        if (local == remote) return MergeResult.Same(local)
        if (local == base) return MergeResult.Merged(remote)
        if (remote == base) return MergeResult.Merged(local)

        val b = splitLines(base)
        val hunks = hunksOf(0, b, splitLines(local)) + hunksOf(1, b, splitLines(remote))
        val sorted = hunks.sortedWith(compareBy({ it.start }, { it.end }, { it.side }))

        // Group the changes into clusters that must be decided together.
        val clusters = ArrayList<MutableList<Hunk>>()
        var clusterEnd = -1
        for (h in sorted) {
            val cur = clusters.lastOrNull()
            val joins = cur != null &&
                (h.start < clusterEnd ||
                    (h.start == clusterEnd && (h.isInsertion || cur.any { it.end == clusterEnd && it.isInsertion })))
            if (joins) {
                cur!!.add(h)
                clusterEnd = maxOf(clusterEnd, h.end)
            } else {
                clusters.add(mutableListOf(h))
                clusterEnd = h.end
            }
        }

        val out = StringBuilder()
        var pos = 0
        for (cluster in clusters) {
            val cs = cluster.minOf { it.start }
            val ce = cluster.maxOf { it.end }
            for (i in pos until cs) out.append(b[i])
            val sides = cluster.map { it.side }.toSet()
            val region = if (sides.size == 1) {
                applyTo(b, cs, ce, cluster)
            } else {
                val l = applyTo(b, cs, ce, cluster.filter { it.side == 0 })
                val r = applyTo(b, cs, ce, cluster.filter { it.side == 1 })
                if (l != r) return MergeResult.Conflict("edits overlap at line ${cs + 1}")
                l
            }
            region.forEach { out.append(it) }
            pos = ce
        }
        for (i in pos until b.size) out.append(b[i])
        return MergeResult.Merged(out.toString())
    }

    /** The base lines [cs, ce) with this set of (one side's) changes applied. */
    private fun applyTo(base: List<String>, cs: Int, ce: Int, hunks: List<Hunk>): List<String> {
        val res = ArrayList<String>()
        var p = cs
        for (h in hunks.sortedWith(compareBy({ it.start }, { it.end }))) {
            for (i in p until h.start) res.add(base[i])
            res.addAll(h.lines)
            p = h.end
        }
        for (i in p until ce) res.add(base[i])
        return res
    }

    private fun hunksOf(side: Int, base: List<String>, other: List<String>): List<Hunk> =
        DiffUtils.diff(base, other).deltas.map {
            Hunk(side, it.source.position, it.source.position + it.source.size(), it.target.lines)
        }

    /** Split into lines, each keeping its terminator. A lone "\r" is not a terminator. */
    internal fun splitLines(text: String): List<String> {
        val lines = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            val nl = text.indexOf('\n', start)
            if (nl < 0) {
                lines.add(text.substring(start))
                break
            }
            lines.add(text.substring(start, nl + 1))
            start = nl + 1
        }
        return lines
    }

    /**
     * Whether a file is safe to merge as text: a known text extension (any
     * case), at most [MAX_BYTES], no NUL byte, and strictly valid UTF-8.
     */
    fun isMergeable(name: String, bytes: ByteArray): Boolean {
        val leaf = name.substringAfterLast('/')
        if (!leaf.contains('.')) return false
        if (leaf.substringAfterLast('.').lowercase() !in TEXT_EXTENSIONS) return false
        if (bytes.size > MAX_BYTES) return false
        if (bytes.any { it == 0.toByte() }) return false
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch (e: java.nio.charset.CharacterCodingException) {
            false
        }
    }
}
