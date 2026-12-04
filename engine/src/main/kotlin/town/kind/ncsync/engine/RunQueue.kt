package town.kind.ncsync.engine

/**
 * Whether a request for a sync of a pair queues a run, given the runs it already has. The app asks WorkManager
 * for those and acts on the answer; the rule lives here so it can be tested.
 *
 * Every sync scans both sides whole, so one waiting run covers any number of requests. Bug (b), the tablet:
 * the app used to add a run behind a running one on every request, and a 2.5-hour first sync collected a
 * queue of them (the 15-minute timer, server pushes, file changes), which then ran back to back for 40 minutes.
 */
object RunQueue {
    enum class Decision {
        /** A run is already waiting; it will see this change too. */
        NOTHING,
        /** Start a run now. */
        START,
        /** One is running and may have scanned before this change: queue one run after it. */
        AFTER_RUNNING,
    }

    /** [waiting]: a run is queued and hasn't started. [force]: a "run it anyway", which always gets its own run. */
    fun decide(running: Boolean, waiting: Boolean, force: Boolean): Decision = when {
        waiting && !force -> Decision.NOTHING
        running -> Decision.AFTER_RUNNING
        else -> Decision.START
    }
}
