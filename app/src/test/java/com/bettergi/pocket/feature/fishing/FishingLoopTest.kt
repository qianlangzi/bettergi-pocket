package com.bettergi.pocket.feature.fishing

import org.junit.Assert.*
import org.junit.Test

class FishingLoopTest {
    private val button = Point(900, 500)
    private val menu = Point(800, 500)
    private val primary = Point(600, 300)
    private val backup = Point(710, 300)
    private val confirm = Point(650, 425)
    private val baits = ViewState.Baits(primary, backup, confirm)
    private val ready = ViewState.Ready(button, menu)
    private val waiting = ViewState.Waiting(button)
    private val loop = FishingSession(0, loop = true, hasBackup = true)
    private var time = 0L

    private fun step(state: ViewState, gap: Long = 100) = loop.advance(time + gap, state).also { time += gap }

    private fun stable(state: ViewState, delay: Long = 100): Action? {
        assertNull(step(state, delay))
        return step(state)
    }

    private fun select(target: Point) {
        assertEquals(Action.Tap(target), stable(baits, 600))
        assertEquals(Action.Tap(confirm), stable(baits, 700))
        assertEquals(Action.Tap(button), stable(ready, 700))
        assertNull(stable(waiting))
    }

    @Test fun usesBackupAfterTimeoutAndStopsAfterTwoMisses() {
        assertEquals(Action.Tap(menu), stable(ready))
        select(primary)
        assertEquals(Action.Tap(button), stable(waiting, 34950))
        assertNull(stable(ready))
        assertEquals(Action.Tap(menu), stable(ready, 1200))
        select(backup)
        assertEquals(Action.Tap(button), stable(waiting, 34950))
        assertNull(stable(ready))
        assertTrue(stable(ready, 1200) is Action.Finish)
        assertNull(step(ready))
    }

    @Test fun successfulCyclesHaveLimitAndNeverClickRecoveryPopups() {
        assertEquals(Action.Tap(menu), stable(ready))
        select(primary)
        for (index in 1..10) {
            assertEquals(Action.Tap(button), step(ViewState.Bite(button)))
            assertNull(step(ViewState.Fight(Gauge(710, 450, 700))))
            assertNull(step(ViewState.Unknown, 2100))
            assertNull(step(ViewState.Unknown, 1200))
            val action = stable(ready)
            if (index == 10) assertTrue(action is Action.Finish)
            else {
                assertEquals(Action.Tap(button), action)
                assertNull(stable(waiting))
            }
        }
    }

    @Test fun missingTargetDoesNotSelectOtherSlot() {
        assertEquals(Action.Tap(menu), stable(ready))
        assertNull(stable(baits.copy(primary = null), 700))
        assertTrue(step(baits, 5100) is Action.Finish)
    }

    @Test fun loopRequiresReadyAndMenuBeforeFirstCast() {
        assertNull(stable(waiting))
        assertTrue(stable(ViewState.Ready(button)) is Action.Finish)
    }

    @Test fun vanishedTargetOrMissingConfirmCannotClick() {
        assertEquals(Action.Tap(menu), stable(ready))
        assertEquals(Action.Tap(primary), stable(baits, 600))
        assertNull(stable(baits.copy(primary = null), 800))
        assertNull(stable(baits.copy(confirm = null), 800))
        assertTrue(step(ViewState.Unknown, 5200) is Action.Finish)
    }

    @Test fun singleModeRequiresOnlyThreeMarks() {
        assertEquals(listOf(Mark.Anchor, Mark.Cast, Mark.Rod), Mark.entries.filter { it.required(false) })
        assertEquals(listOf(Mark.Lift, Mark.Backup), Mark.entries.filterNot { it.required(true) })
    }
}
