package town.kind.ncsync

import android.content.Context
import town.kind.ncsync.engine.RelPath
import town.kind.ncsync.engine.parent

/**
 * How the phone folder is scanned: how many folders are read at once (one setting for the app, since it's
 * about the device), and which folders a change trigger named since the last run took them.
 */
object Scan {
    private const val PREFS = "scan"
    private const val KEY_READS = "readsAtOnce"
    private const val FULL = "*"

    /**
     * One folder read at a time per core. Reads mostly wait on Android's storage layer, not the CPU, so this
     * is a starting point, not a law: on a Pixel 8 (9 cores) 8 at a time was fastest and 12–16 slower.
     */
    fun recommended(): Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)

    val range = 1..64

    fun readsAtOnce(context: Context): Int =
        prefs(context).getInt(KEY_READS, 0).takeIf { it in range } ?: recommended()

    fun setReadsAtOnce(context: Context, n: Int) { prefs(context).edit().putInt(KEY_READS, n).apply() }

    /**
     * Adds what a trigger saw to [pairId]'s waiting scope: each changed path's folder (its direct children),
     * and a changed folder in full. [full] (a delete, too many changes to list, the root itself) wins over all.
     */
    @Synchronized
    fun noteChanged(context: Context, pairId: Long, paths: Collection<Pair<RelPath, Boolean>>, full: Boolean) {
        val key = key(pairId)
        val now = prefs(context).getStringSet(key, emptySet())!!.toMutableSet()
        if (full || paths.any { it.first.isEmpty() }) { now.clear(); now += FULL }
        else if (FULL !in now) for ((p, isDir) in paths) {
            now += "f:" + (p.parent() ?: "")
            if (isDir) now += "d:$p"
        }
        prefs(context).edit().putStringSet(key, now).commit()
    }

    /**
     * Takes [pairId]'s waiting scope and clears it, at the start of a run: changes that arrive during the run
     * wait for the next one. Null means scan everything (nothing was noted, or something asked for a full scan).
     * The map is folder to deep (true: everything under it; false: its direct children), as
     * [town.kind.ncsync.engine.LocalScanner.scanScoped] takes it.
     */
    @Synchronized
    fun takeScope(context: Context, pairId: Long): Map<RelPath, Boolean>? {
        val key = key(pairId)
        val now = prefs(context).getStringSet(key, emptySet())!!.toSet()
        prefs(context).edit().remove(key).commit()
        if (now.isEmpty() || FULL in now) return null
        val out = mutableMapOf<RelPath, Boolean>()
        for (s in now) {
            val deep = s.startsWith("d:")
            val p = s.substring(2)
            out[p] = deep || (out[p] ?: false)
        }
        return out
    }

    private fun key(pairId: Long) = "changed-$pairId"
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
