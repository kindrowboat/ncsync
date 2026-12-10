package town.kind.ncsync.engine

import kotlin.math.abs

/** What happened to one path since the last sync, looking at both sides and the record. */
sealed class Change {
    abstract val path: RelPath
    abstract val isDir: Boolean

    data class Unchanged(override val path: RelPath, override val isDir: Boolean) : Change()
    data class LocalChanged(override val path: RelPath, val local: LocalEntry, val remote: RemoteEntry, val record: FileRecord) : Change() { override val isDir = false }
    data class RemoteChanged(override val path: RelPath, val local: LocalEntry, val remote: RemoteEntry, val record: FileRecord) : Change() { override val isDir = false }
    data class BothChanged(override val path: RelPath, val local: LocalEntry, val remote: RemoteEntry, val record: FileRecord) : Change() { override val isDir = false }

    data class NewLocal(override val path: RelPath, val local: LocalEntry) : Change() { override val isDir get() = local.isDir }
    data class NewRemote(override val path: RelPath, val remote: RemoteEntry) : Change() { override val isDir get() = remote.isDir }
    /** New on both sides with no record. [same]: folders, or files whose size and mtime (or hash) agree. */
    data class NewBoth(override val path: RelPath, val local: LocalEntry, val remote: RemoteEntry, val same: Boolean) : Change() { override val isDir get() = local.isDir && remote.isDir }

    /** Gone from the phone. [remoteChanged]: the server copy changed since the last sync. */
    data class DeletedLocal(override val path: RelPath, val remote: RemoteEntry, val record: FileRecord, val remoteChanged: Boolean) : Change() { override val isDir get() = record.isDir }
    /** Gone from the server. [localChanged]: the phone copy changed since the last sync. */
    data class DeletedRemote(override val path: RelPath, val local: LocalEntry, val record: FileRecord, val localChanged: Boolean) : Change() { override val isDir get() = record.isDir }
    data class DeletedBoth(override val path: RelPath, val record: FileRecord) : Change() { override val isDir get() = record.isDir }

    /** Moved on the server (same file ID at a new path). Content changes, if any, are classified at [path]. */
    data class MovedRemote(val from: RelPath, override val path: RelPath, override val isDir: Boolean) : Change()
    /** Moved on the phone (same name, size and mtime at a new path). */
    data class MovedLocal(val from: RelPath, override val path: RelPath, override val isDir: Boolean) : Change()

    /** A file on one side is a folder on the other. */
    data class TypeConflict(
        override val path: RelPath, val localIsDir: Boolean?, val remoteIsDir: Boolean?,
        val local: LocalEntry? = null, val remote: RemoteEntry? = null,
    ) : Change() { override val isDir = false }
}

data class Classification(
    val changes: List<Change>,
    /** Paths skipped because of an ignore rule, with the rule that matched. */
    val ignored: List<Pair<RelPath, IgnoreRule>>,
    /**
     * Paths skipped because the phone can't hold their name (finding (c)), with why. Only the topmost of a
     * skipped folder is listed; everything inside it is skipped too.
     */
    val unstorable: List<Pair<RelPath, String>> = emptyList(),
)

/**
 * Sorts every path under a folder pair into a [Change], from the two
 * snapshots and the records of the last sync.
 */
class Classifier(
    private val ignore: IgnoreRules = IgnoreRules.NONE,
    /** Server mtimes have one-second precision. */
    private val mtimeToleranceMs: Long = 1000,
    /**
     * Why the phone can't hold [RelPath]'s name, or null if it can ([PhoneNames.problem] on a phone). A server
     * path with such a name that the phone has never held (not on the phone, no record) is left out, like an
     * ignored one: it isn't downloaded, and it's never deleted for being missing on the phone.
     */
    private val cantStore: (RelPath) -> String? = { null },
) {
    fun classify(
        local: Snapshot<LocalEntry>,
        remote: Snapshot<RemoteEntry>,
        records: Collection<FileRecord>,
    ): Classification {
        val ignored = mutableListOf<Pair<RelPath, IgnoreRule>>()
        fun keep(path: RelPath, isDir: Boolean): Boolean {
            val rule = ignore.matchingRule(path, isDir) ?: return true
            ignored += path to rule
            return false
        }
        // Only a server path the phone has never held is skipped for its name: one that is on the phone, or
        // was synced before, evidently can be stored, and must keep syncing (deletes included).
        val recorded = records.mapTo(HashSet()) { it.path }
        val unstorable = mutableListOf<Pair<RelPath, String>>()
        fun storable(path: RelPath): Boolean {
            if (path in local.byPath || path in recorded) return true
            val why = cantStore(path) ?: return true
            unstorable += path to why
            return false
        }
        val loc = LinkedHashMap<RelPath, LocalEntry>().apply { local.byPath.values.filter { keep(it.path, it.isDir) }.forEach { put(it.path, it) } }
        val rem = LinkedHashMap<RelPath, RemoteEntry>().apply {
            remote.byPath.values.filter { keep(it.path, it.isDir) && storable(it.path) }.forEach { put(it.path, it) }
        }
        val rec = LinkedHashMap<RelPath, FileRecord>().apply {
            records.filter { ignore.matchingRule(it.path, it.isDir) == null }.forEach { put(it.path, it) }
        }

        val moves = mutableListOf<Change>()
        detectRemoteMoves(loc, rem, rec, moves)
        detectLocalMoves(loc, rem, rec, moves)

        val changes = mutableListOf<Change>()
        changes += moves
        val all = (loc.keys + rem.keys + rec.keys).toSortedSet()
        for (path in all) changes += classifyOne(path, loc[path], rem[path], rec[path])
        val skipped = unstorable.distinctBy { it.first }
        return Classification(changes, ignored.distinctBy { it.first }.sortedBy { it.first },
            skipped.filter { (p, _) -> skipped.none { (q, _) -> q != p && p.isAtOrUnder(q) } }.sortedBy { it.first })
    }

    private fun classifyOne(path: RelPath, l: LocalEntry?, r: RemoteEntry?, rec: FileRecord?): Change {
        if (l != null && r != null && l.isDir != r.isDir) return Change.TypeConflict(path, l.isDir, r.isDir, l, r)
        if (rec == null) return when {
            l != null && r != null -> Change.NewBoth(path, l, r, same = l.isDir || sameContent(l, r))
            l != null -> Change.NewLocal(path, l)
            r != null -> Change.NewRemote(path, r)
            else -> error("unreachable")
        }
        if (l != null && l.isDir != rec.isDir || r != null && r.isDir != rec.isDir)
            return Change.TypeConflict(path, l?.isDir, r?.isDir, l, r)
        return when {
            l != null && r != null -> {
                if (rec.isDir) return Change.Unchanged(path, true)
                val lc = localChanged(rec, l)
                val rc = remoteChanged(rec, r)
                when {
                    lc && rc -> Change.BothChanged(path, l, r, rec)
                    lc -> Change.LocalChanged(path, l, r, rec)
                    rc -> Change.RemoteChanged(path, l, r, rec)
                    else -> Change.Unchanged(path, false)
                }
            }
            l != null -> Change.DeletedRemote(path, l, rec, localChanged = !rec.isDir && localChanged(rec, l))
            r != null -> Change.DeletedLocal(path, r, rec, remoteChanged = !rec.isDir && remoteChanged(rec, r))
            else -> Change.DeletedBoth(path, rec)
        }
    }

    private fun localChanged(rec: FileRecord, l: LocalEntry): Boolean =
        if (l.hash != null && rec.hash != null) l.hash != rec.hash
        else l.size != rec.localSize || l.mtime != rec.localMtime

    private fun remoteChanged(rec: FileRecord, r: RemoteEntry): Boolean =
        r.fileId != rec.fileId || r.etag != rec.etag

    private fun sameContent(l: LocalEntry, r: RemoteEntry): Boolean =
        l.size == r.size && abs(l.mtime - r.mtime) <= mtimeToleranceMs

    /**
     * A record whose file ID now sits at another path on the server was moved
     * there. The record (and the phone's copy, in the snapshot) is moved to
     * the new path, so any content change is then classified as usual.
     * A moved folder becomes one move; the moves of its contents are implied.
     */
    private fun detectRemoteMoves(
        loc: MutableMap<RelPath, LocalEntry>,
        rem: MutableMap<RelPath, RemoteEntry>,
        rec: MutableMap<RelPath, FileRecord>,
        out: MutableList<Change>,
    ) {
        val remoteById = rem.values.associateBy { it.fileId }
        val pairs = rec.values.mapNotNull { r ->
            val now = remoteById[r.fileId] ?: return@mapNotNull null
            if (now.path == r.path || now.isDir != r.isDir) null else r.path to now.path
        }.sortedBy { it.first.count { c -> c == '/' } }
        val done = mutableListOf<Pair<RelPath, RelPath>>()
        for ((from, to) in pairs) {
            // Implied by a folder move already applied?
            if (done.any { (f, t) -> from.isAtOrUnder(f) && to == t + from.removePrefix(f) }) continue
            val record = rec[from] ?: continue
            if (loc[from] == null || (to in loc && !to.isAtOrUnder(from))) {
                // Gone or blocked on the phone: forget the old record, and let the
                // new path come down as new.
                rec.keys.filter { it.isAtOrUnder(from) }.forEach { rec.remove(it) }
                continue
            }
            rebase(loc, from, to) { e, p -> e.copy(path = p) }
            rebase(rec, from, to) { e, p -> e.copy(path = p) }
            out += Change.MovedRemote(from, to, record.isDir)
            done += from to to
        }
    }

    /**
     * A record missing on the phone, still unchanged on the server, whose name,
     * size and mtime (or hash) match exactly one new file on the phone, was
     * moved there. Folders: a missing folder whose files all moved into one new
     * folder becomes one folder move.
     */
    private fun detectLocalMoves(
        loc: MutableMap<RelPath, LocalEntry>,
        rem: MutableMap<RelPath, RemoteEntry>,
        rec: MutableMap<RelPath, FileRecord>,
        out: MutableList<Change>,
    ) {
        val newLocalFiles = loc.values.filter { !it.isDir && it.path !in rec && it.path !in rem }
        val missing = rec.values.filter { r ->
            !r.isDir && r.path !in loc && rem[r.path]?.let { it.fileId == r.fileId && it.etag == r.etag } == true
        }
        fun matches(r: FileRecord, l: LocalEntry) = l.path.name() == r.path.name() &&
            (if (l.hash != null && r.hash != null) l.hash == r.hash else l.size == r.localSize && l.mtime == r.localMtime)

        val fileMoves = missing.mapNotNull { r ->
            val cands = newLocalFiles.filter { matches(r, it) }
            if (cands.size != 1) return@mapNotNull null
            val l = cands.single()
            if (missing.count { matches(it, l) } != 1) null else r.path to l.path
        }
        if (fileMoves.isEmpty()) return

        // Collapse into folder moves where a whole recorded folder moved.
        val folderMoves = mutableListOf<Pair<RelPath, RelPath>>()
        val missingDirs = rec.values.filter { it.isDir && it.path !in loc && rem[it.path]?.fileId == it.fileId }
            .sortedBy { it.path.count { c -> c == '/' } }
        for (d in missingDirs) {
            if (folderMoves.any { d.path.isAtOrUnder(it.first) }) continue
            val inside = rec.values.filter { !it.isDir && it.path.isAtOrUnder(d.path) }
            if (inside.isEmpty()) continue
            val targets = inside.map { r -> fileMoves.firstOrNull { it.first == r.path }?.second ?: return@map null }
            if (targets.any { it == null }) continue
            val newRoots = inside.zip(targets).map { (r, t) ->
                val rel = r.path.removePrefix(d.path)
                if (t!!.endsWith(rel)) t.removeSuffix(rel) else null
            }.toSet()
            val root = newRoots.singleOrNull() ?: continue
            if (loc[root]?.isDir == true && root !in rec && root !in rem) folderMoves += d.path to root
        }

        val applied = mutableListOf<Pair<RelPath, RelPath>>()
        for ((from, to) in folderMoves) {
            rebase(rem, from, to) { e, p -> e.copy(path = p) }
            rebase(rec, from, to) { e, p -> e.copy(path = p) }
            out += Change.MovedLocal(from, to, true)
            applied += from to to
        }
        for ((from, to) in fileMoves) {
            if (applied.any { from.isAtOrUnder(it.first) }) continue
            rebase(rem, from, to) { e, p -> e.copy(path = p) }
            rebase(rec, from, to) { e, p -> e.copy(path = p) }
            out += Change.MovedLocal(from, to, false)
        }
    }

    private fun <E> rebase(map: MutableMap<RelPath, E>, from: RelPath, to: RelPath, copy: (E, RelPath) -> E) {
        val moving = map.keys.filter { it.isAtOrUnder(from) }
        val moved = moving.map { old -> map.remove(old)!! to (to + old.removePrefix(from)) }
        moved.forEach { (e, p) -> map[p] = copy(e, p) }
    }
}
