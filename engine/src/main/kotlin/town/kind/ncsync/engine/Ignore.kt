package town.kind.ncsync.engine

/**
 * Ignore rules. Nothing is ignored unless a rule says so, and every rule can
 * be deleted. A new folder pair starts with [StartingRules.forNewPair], which
 * setup copies into the pair's own rules; after that they are the user's.
 *
 * Pattern syntax (a subset of gitignore's, chosen so the same line means the
 * same thing in `.ncsync_ignore` and in the desktop client's file):
 * - `*` any run of characters except `/`; `**` any run including `/`;
 *   `?` one character except `/`; `[abc]`, `[a-z]`, `[!abc]` character classes.
 * - A trailing `/` matches folders only.
 * - A pattern with a `/` anywhere but the end is anchored to the pair root
 *   (a leading `/` is dropped). Otherwise it matches a name at any depth.
 * - When a folder matches, everything inside it is ignored too.
 * Negation (`!pattern`) is not supported; such lines are reported, not used.
 */
enum class RuleHome {
    /** In the app's own database, for this device only. The default. */
    DEVICE,
    /** In `.ncsync_ignore` at the root of the Nextcloud folder, read by every ncsync install. */
    NCSYNC_FILE,
    /** In the Nextcloud desktop client's ignore file, so it skips the path too. */
    DESKTOP_CLIENT_FILE,
}

data class IgnoreRule(val pattern: String, val home: RuleHome = RuleHome.DEVICE) {
    init { require(pattern.isNotBlank()) { "empty ignore pattern" } }
}

class IgnorePattern(val source: String) {
    val dirOnly: Boolean
    private val anchored: Boolean
    private val regex: Regex

    init {
        var p = source.trim()
        dirOnly = p.endsWith("/")
        p = p.trimEnd('/')
        anchored = p.contains('/')
        p = p.trimStart('/')
        require(p.isNotEmpty()) { "pattern matches nothing: '$source'" }
        regex = Regex(globToRegex(p))
    }

    /** Does the pattern match this exact path (not counting its ancestors)? */
    fun matchesExactly(path: RelPath, isDir: Boolean): Boolean {
        if (dirOnly && !isDir) return false
        return if (anchored) regex.matches(path) else regex.matches(path.name())
    }

    override fun toString() = source
}

class IgnoreRules(val rules: List<IgnoreRule>) {
    private val patterns = rules.map { IgnorePattern(it.pattern) }

    /** True if [path], or any folder above it, matches a rule. */
    fun isIgnored(path: RelPath, isDir: Boolean): Boolean {
        if (patterns.isEmpty()) return false
        if (patterns.any { it.matchesExactly(path, isDir) }) return true
        var p = path.parent()
        while (p != null) {
            val dir = p
            if (patterns.any { it.matchesExactly(dir, true) }) return true
            p = p.parent()
        }
        return false
    }

    /** The rule that ignores [path], for explaining a skip in the log. */
    fun matchingRule(path: RelPath, isDir: Boolean): IgnoreRule? {
        rules.forEachIndexed { i, r -> if (patterns[i].matchesExactly(path, isDir)) return r }
        var p = path.parent()
        while (p != null) {
            val dir = p
            rules.forEachIndexed { i, r -> if (patterns[i].matchesExactly(dir, true)) return r }
            p = p.parent()
        }
        return null
    }

    companion object {
        val NONE = IgnoreRules(emptyList())
    }
}

/**
 * The rules a new folder pair starts with, all on this device only. They are
 * copied in at setup and are ordinary rules from then on: the user can delete
 * them, and the engine never adds them back.
 */
object StartingRules {
    /**
     * Obsidian's `.trash/` folder (Ko-op's choice, 2026-11-28). A note Obsidian
     * moves there is gone from the vault, so ncsync sees a delete and sends it
     * to Nextcloud's trash; the `.trash/` copy stays on this phone. Unanchored,
     * so it also covers a vault one or more folders inside the pair.
     */
    val OBSIDIAN_TRASH = IgnoreRule(".trash/", RuleHome.DEVICE)

    fun forNewPair(): List<IgnoreRule> = listOf(OBSIDIAN_TRASH)
}

/** A pattern file: `.ncsync_ignore`, or the desktop client's exclude list. */
object IgnoreFile {
    data class Parsed(val patterns: List<String>, val unsupported: List<String>)

    /**
     * One pattern per line; blank lines and `#` comments are skipped. The
     * desktop client marks some lines with a leading `]` (an extra flag of its
     * own); the flag is dropped here, the pattern kept.
     */
    fun parse(text: String): Parsed {
        val patterns = mutableListOf<String>()
        val unsupported = mutableListOf<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r').trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val p = line.removePrefix("]")
            if (p.startsWith("!")) unsupported += line
            else if (p.isNotBlank() && p.trim('/').isNotEmpty()) patterns += p
            else unsupported += line
        }
        return Parsed(patterns, unsupported)
    }

    fun format(patterns: List<String>, header: String? = null): String = buildString {
        header?.lineSequence()?.forEach { append("# ").append(it).append('\n') }
        patterns.forEach { append(it).append('\n') }
    }
}

internal fun globToRegex(glob: String): String {
    val sb = StringBuilder()
    var i = 0
    while (i < glob.length) {
        val c = glob[i]
        when {
            c == '*' && glob.startsWith("**/", i) -> { sb.append("(?:.*/)?"); i += 3; continue }
            c == '*' && glob.startsWith("**", i) -> { sb.append(".*"); i += 2; continue }
            c == '*' -> sb.append("[^/]*")
            c == '?' -> sb.append("[^/]")
            c == '[' -> {
                val end = glob.indexOf(']', i + 2)
                if (end < 0) sb.append("\\[") else {
                    var body = glob.substring(i + 1, end)
                    val neg = body.startsWith("!") || body.startsWith("^")
                    if (neg) body = body.substring(1)
                    sb.append('[').append(if (neg) "^/" else "")
                    body.forEach { ch -> if (ch == '\\' || ch == '[' || ch == ']' || ch == '^' || ch == '&') sb.append('\\'); sb.append(ch) }
                    sb.append(']')
                    i = end + 1
                    continue
                }
            }
            "\\.^$+{}()|".indexOf(c) >= 0 -> sb.append('\\').append(c)
            else -> sb.append(c)
        }
        i++
    }
    return sb.toString()
}
