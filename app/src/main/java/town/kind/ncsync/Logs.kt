package town.kind.ncsync

/**
 * How much the logcat lines say. Debug and dev builds (Ko-op's own) log in detail: file paths, and error
 * messages, which can name a file or the server. A release build, for anyone, logs neither: an error shows
 * as its kind only, and [d] lines are left out. Logcat ends up in bug reports, so it shouldn't hold paths.
 */
internal object Logs {
    /** True in debug and dev builds; false in release. */
    val detailed: Boolean = BuildConfig.DETAILED_LOGS

    /** The error in full when [detailed], or just its kind ("FileNotFoundException"). */
    fun err(e: Throwable): String = if (detailed) e.toString() else e.javaClass.simpleName

    /** The path when [detailed], or a placeholder. */
    fun path(p: String): String = if (detailed) p else "(path hidden)"
}
