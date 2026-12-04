package town.kind.ncsync.engine

import town.kind.ncsync.engine.RunQueue.Decision
import kotlin.test.Test
import kotlin.test.assertEquals

class RunQueueTest {
    @Test fun nothingQueuedStartsARun() = assertEquals(Decision.START, RunQueue.decide(running = false, waiting = false, force = false))

    @Test fun aRunningSyncGetsOneRunAfterIt() = assertEquals(Decision.AFTER_RUNNING, RunQueue.decide(running = true, waiting = false, force = false))

    /** Bug (b): a request while one runs and another already waits adds nothing. */
    @Test fun oneWaitingRunIsEnough() {
        assertEquals(Decision.NOTHING, RunQueue.decide(running = true, waiting = true, force = false))
        assertEquals(Decision.NOTHING, RunQueue.decide(running = false, waiting = true, force = false))
    }

    /** Many requests during one long run leave exactly one run queued behind it. */
    @Test fun aLongRunCollectsOneFollowUp() {
        var waiting = 0
        repeat(54) { if (RunQueue.decide(running = true, waiting = waiting > 0, force = false) != Decision.NOTHING) waiting++ }
        assertEquals(1, waiting)
    }

    @Test fun runItAnywayAlwaysQueues() {
        assertEquals(Decision.AFTER_RUNNING, RunQueue.decide(running = true, waiting = true, force = true))
        assertEquals(Decision.START, RunQueue.decide(running = false, waiting = true, force = true))
    }
}
