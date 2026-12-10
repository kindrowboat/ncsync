package town.kind.ncsync.engine

/** One step of a sync. Nothing here touches a file or the network; [Plan] is just a list. */
sealed class Action {
    abstract val path: RelPath

    data class MoveLocal(val from: RelPath, override val path: RelPath) : Action()
    data class MoveRemote(val from: RelPath, override val path: RelPath) : Action()
    data class MkdirLocal(override val path: RelPath) : Action()
    data class MkdirRemote(override val path: RelPath) : Action()
    /** [ifMatch]: the ETag the server copy must still have (null: the file must not exist yet). */
    data class Upload(override val path: RelPath, val size: Long, val ifMatch: String?) : Action()
    data class Download(override val path: RelPath, val size: Long) : Action()
    /**
     * Deletes go to the app's trash folder (local) or Nextcloud's trash (remote).
     * [ifMatch]: for a file, the ETag the server copy must still have. Always null
     * for a folder, which is checked entry by entry instead ([Transfers.deleteRemoteFolder]).
     */
    data class DeleteLocal(override val path: RelPath, val isDir: Boolean) : Action()
    data class DeleteRemote(override val path: RelPath, val isDir: Boolean, val ifMatch: String?) : Action()
    /** Both sides already agree: just write the record. */
    data class Adopt(override val path: RelPath) : Action()
    /** Gone on both sides: drop the record. */
    data class Forget(override val path: RelPath) : Action()
    /**
     * Changed on both sides: try a three-way text merge against the saved base;
     * without a usable base, or if the edits overlap, keep both versions
     * instead (see [KeepBoth]). [record] is what the last sync left.
     */
    data class Merge(override val path: RelPath, val record: FileRecord, val local: LocalEntry, val remote: RemoteEntry) : Action()
    /**
     * Keep both versions. The version on [rename]'s side becomes
     * `name (conflicted copy ...)` and is synced as a new file; the other
     * side's version keeps the name. For two files that is the phone's; for a
     * file against a folder, the file's side.
     */
    data class KeepBoth(
        override val path: RelPath, val rename: Side, val reason: String,
        val local: LocalEntry, val remote: RemoteEntry,
    ) : Action()
    /** Not resolved: reported only, nothing is changed on either side. */
    data class Conflict(override val path: RelPath, val reason: String) : Action()
}

enum class Side { LOCAL, REMOTE }

/** What the scans saw, for the executor's empty-side guard. The default is a normal, non-empty pair. */
data class ScanFacts(
    val localEntries: Int = 1, val remoteEntries: Int = 1,
    val localRootMissing: Boolean = false, val remoteRootMissing: Boolean = false,
)

/** [redated]: records whose phone mtime was corrected before planning, the content being the same ([SyncEngine]). */
data class Plan(
    val actions: List<Action>, val classification: Classification, val scan: ScanFacts = ScanFacts(),
    val redated: List<RelPath> = emptyList(),
) {
    val conflicts get() = actions.filterIsInstance<Action.Conflict>()
    val merges get() = actions.filterIsInstance<Action.Merge>()
    val keepBoths get() = actions.filterIsInstance<Action.KeepBoth>()
    val localDeletes get() = actions.filterIsInstance<Action.DeleteLocal>()
    val remoteDeletes get() = actions.filterIsInstance<Action.DeleteRemote>()
    val isEmpty get() = actions.none { it !is Action.Adopt && it !is Action.Forget }
}

object Planner {
    fun plan(c: Classification): Plan {
        val moves = mutableListOf<Action>()
        val mkdirs = mutableListOf<Action>()
        val transfers = mutableListOf<Action>()
        val deletes = mutableListOf<Action>()
        val records = mutableListOf<Action>()
        val conflicts = mutableListOf<Action>()
        val resolutions = mutableListOf<Action>()

        for (ch in c.changes) when (ch) {
            is Change.Unchanged -> {}
            is Change.MovedRemote -> moves += Action.MoveLocal(ch.from, ch.path)
            is Change.MovedLocal -> moves += Action.MoveRemote(ch.from, ch.path)
            is Change.LocalChanged -> transfers += Action.Upload(ch.path, ch.local.size, ch.record.etag)
            is Change.RemoteChanged -> transfers += Action.Download(ch.path, ch.remote.size)
            is Change.BothChanged -> resolutions += Action.Merge(ch.path, ch.record, ch.local, ch.remote)
            is Change.NewLocal ->
                if (ch.isDir) mkdirs += Action.MkdirRemote(ch.path) else transfers += Action.Upload(ch.path, ch.local.size, null)
            is Change.NewRemote ->
                if (ch.isDir) mkdirs += Action.MkdirLocal(ch.path) else transfers += Action.Download(ch.path, ch.remote.size)
            is Change.NewBoth ->
                if (ch.same) records += Action.Adopt(ch.path)
                else resolutions += Action.KeepBoth(ch.path, Side.LOCAL, "new on both sides, different content", ch.local, ch.remote)
            is Change.DeletedLocal ->
                // The server copy changed since: bring it back rather than lose the change.
                if (ch.remoteChanged) transfers += Action.Download(ch.path, ch.remote.size)
                // Files carry the ETag for If-Match. Folders carry none: Nextcloud refuses
                // If-Match on a folder DELETE, so the executor lists the folder again instead.
                else deletes += Action.DeleteRemote(ch.path, ch.isDir, if (ch.isDir) null else ch.remote.etag)
            is Change.DeletedRemote ->
                if (ch.localChanged) transfers += Action.Upload(ch.path, ch.local.size, null)
                else deletes += Action.DeleteLocal(ch.path, ch.isDir)
            is Change.DeletedBoth -> records += Action.Forget(ch.path)
            is Change.TypeConflict -> {
                val l = ch.local; val r = ch.remote
                // Both sides present and of different kinds: the file's side becomes the copy.
                // Anything murkier (one side missing) is only reported.
                if (l != null && r != null && l.isDir != r.isDir)
                    resolutions += Action.KeepBoth(ch.path, if (l.isDir) Side.REMOTE else Side.LOCAL, "a file on one side, a folder on the other", l, r)
                else conflicts += Action.Conflict(ch.path, "a file on one side, a folder on the other")
            }
        }

        // A deleted folder whose recreated contents are being kept can't be deleted:
        // drop that folder delete and recreate the folder instead.
        val kept = (transfers + conflicts + resolutions).map { it.path }
        val blocked = deletes.filter { d -> (d as? Action.DeleteLocal)?.isDir == true || (d as? Action.DeleteRemote)?.isDir == true }
            .filter { d -> kept.any { it.isAtOrUnder(d.path) && it != d.path } }
        for (d in blocked) {
            deletes.remove(d)
            mkdirs += if (d is Action.DeleteRemote) Action.MkdirLocal(d.path) else Action.MkdirRemote(d.path)
        }

        return Plan(
            moves.sortedBy { depth(it.path) } +
                // Resolutions come right after the moves, before anything lands in a path they're clearing.
                resolutions.sortedBy { it.path } +
                mkdirs.sortedWith(compareBy({ depth(it.path) }, { it.path })) +
                transfers.sortedBy { it.path } +
                collapseDeletes(deletes) +
                conflicts.sortedBy { it.path } +
                records.sortedBy { it.path },
            c,
        )
    }

    /** Delete a folder once, not each thing inside it; deepest first otherwise. */
    private fun collapseDeletes(deletes: List<Action>): List<Action> {
        val dirs = deletes.filter { (it as? Action.DeleteLocal)?.isDir == true || (it as? Action.DeleteRemote)?.isDir == true }
        return deletes.filter { d ->
            dirs.none { dir -> dir::class == d::class && dir.path != d.path && d.path.isAtOrUnder(dir.path) }
        }.sortedWith(compareByDescending<Action> { depth(it.path) }.thenBy { it.path })
    }

    private fun depth(p: RelPath) = p.count { it == '/' }
}

/** The dry run: a plan as text. Prints, does nothing. */
object DryRun {
    fun format(plan: Plan, maxPerSection: Int = 200): String = buildString {
        val groups = plan.actions.groupBy { label(it) }
        val restored = plan.classification.changes.filterIsInstance<Change.DeletedRemote>().map { it.path }.toSet()
        val order = listOf("move on phone", "move on server", "make folder on phone", "make folder on server",
            "upload", "download", "merge", "keep both", "delete on phone", "delete on server", "CONFLICT", "already in sync", "forget")
        appendLine("Dry run: nothing will be changed.")
        appendLine(summary(plan))
        for (label in order) {
            val acts = groups[label] ?: continue
            appendLine()
            appendLine("$label (${acts.size}):")
            acts.take(maxPerSection).forEach { appendLine("  " + line(it, restored)) }
            if (acts.size > maxPerSection) appendLine("  … and ${acts.size - maxPerSection} more")
        }
        val skipped = plan.classification.unstorable
        if (skipped.isNotEmpty()) {
            appendLine()
            appendLine("skipped, the phone can't store the name (${skipped.size}):")
            skipped.take(maxPerSection).forEach { (p, why) -> appendLine("  $p: $why") }
            if (skipped.size > maxPerSection) appendLine("  … and ${skipped.size - maxPerSection} more")
        }
        val ign = plan.classification.ignored
        if (ign.isNotEmpty()) {
            appendLine()
            appendLine("ignored (${ign.size}):")
            ign.groupBy { it.second }.forEach { (rule, paths) ->
                appendLine("  ${rule.pattern}  [${rule.home.name.lowercase()}]: ${paths.size} path(s)")
            }
        }
    }

    /**
     * One line of counts. With [resolved] (after a run), merges and kept-both copies are counted
     * from what the executor did, since a planned merge can end as a kept-both copy or as
     * "same on both sides". Without it (a dry run), they're what the plan will try.
     */
    fun summary(plan: Plan, resolved: List<Resolution>? = null): String {
        val a = plan.actions
        val up = a.filterIsInstance<Action.Upload>()
        val down = a.filterIsInstance<Action.Download>()
        val resolutions = if (resolved == null) "${plan.merges.size} merge(s) to try, ${plan.keepBoths.size} to keep both"
            else "${resolved.count { it is Resolution.Merged }} merge(s), ${resolved.count { it is Resolution.KeptBoth }} kept both"
        val same = resolved?.count { it is Resolution.Same } ?: 0
        return "${up.size} upload(s) (${human(up.sumOf { it.size })}), ${down.size} download(s) (${human(down.sumOf { it.size })}), " +
            "${plan.localDeletes.size} delete(s) on phone, ${plan.remoteDeletes.size} on server, " +
            "${a.count { it is Action.MoveLocal || it is Action.MoveRemote }} move(s), $resolutions, ${plan.conflicts.size} conflict(s), " +
            "${a.count { it is Action.Adopt } + plan.classification.changes.count { it is Change.Unchanged } + same} already in sync" +
            plan.classification.unstorable.size.let { if (it > 0) ", $it skipped (a name the phone can't store)" else "" }
    }

    private fun label(a: Action) = when (a) {
        is Action.MoveLocal -> "move on phone"
        is Action.MoveRemote -> "move on server"
        is Action.MkdirLocal -> "make folder on phone"
        is Action.MkdirRemote -> "make folder on server"
        is Action.Upload -> "upload"
        is Action.Download -> "download"
        is Action.DeleteLocal -> "delete on phone"
        is Action.DeleteRemote -> "delete on server"
        is Action.Merge -> "merge"
        is Action.KeepBoth -> "keep both"
        is Action.Conflict -> "CONFLICT"
        is Action.Adopt -> "already in sync"
        is Action.Forget -> "forget"
    }

    /** [restored]: paths deleted on the server but changed on the phone, so uploaded again. */
    private fun line(a: Action, restored: Set<RelPath>) = when (a) {
        is Action.MoveLocal -> "${a.from} → ${a.path}"
        is Action.MoveRemote -> "${a.from} → ${a.path}"
        is Action.Upload -> "${a.path}  (${human(a.size)}${when {
            a.ifMatch != null -> ""
            a.path in restored -> ", deleted on the server but changed on the phone"
            else -> ", new"
        }})"
        is Action.Download -> "${a.path}  (${human(a.size)})"
        is Action.DeleteLocal -> a.path + if (a.isDir) "/" else ""
        is Action.DeleteRemote -> a.path + if (a.isDir) "/" else ""
        is Action.Merge -> "${a.path}: changed on both sides; merged if the edits don't overlap, else both kept"
        is Action.KeepBoth -> "${a.path}: ${a.reason}; the ${if (a.rename == Side.LOCAL) "phone" else "server"} version becomes a conflicted copy"
        is Action.Conflict -> "${a.path}: ${a.reason}"
        else -> a.path
    }

    fun human(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024L * 1024 -> "%.1f KB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024)
        else -> "%.2f GB".format(bytes / 1024.0 / 1024 / 1024)
    }
}
