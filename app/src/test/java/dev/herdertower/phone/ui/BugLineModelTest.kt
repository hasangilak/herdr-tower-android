package dev.herdertower.phone.ui

import dev.herdertower.phone.api.BugLine
import dev.herdertower.phone.api.FindingMove
import dev.herdertower.phone.api.TowerApiException
import dev.herdertower.phone.api.UnreachableException
import dev.herdertower.phone.api.WaitingFinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The line's words, as the Mac's panel has them (herder-tower `orb/model.rs` and `orb/panel/window.rs`). */
class BugLineModelTest {
    private val min = 60_000L
    private val f12 = WaitingFinding(place = 1, id = "f12", title = "The total ignores a voucher", space = "checkout", queuedAt = 0, again = 2, url = "https://claude.ai/code/artifact/0000-f12")
    private val f14 = WaitingFinding(place = 2, id = "f14", title = "Search drops a letter", space = "search", queuedAt = 0)

    @Test fun theHeadAndWhyTheyWait() {
        val full = BugLine(cap = 4, atWork = 5, full = "5 bug spaces at work, at most 4 at once", queued = listOf(f12, f14))
        assertEquals("Waiting for a bug space · 2", BugLineModel.head(full))
        assertEquals("5 bug spaces at work, at most 4 at once. Each opens by itself, first first, when a bug space closes, goes quiet or ready.", BugLineModel.why(full))
        // Room now: the first opens soon.
        assertEquals("3 at work, at most 4: the first opens at the tower's next look.", BugLineModel.why(full.copy(atWork = 3, full = null)))
        assertEquals("2 at work, no cap: the first opens at the tower's next look.", BugLineModel.why(BugLine(cap = 0, atWork = 2)))
        // The session cap's reason, as the tower words it.
        assertEquals(
            "9 sessions live on this Mac, the towers' included, at most 8 before a bug space opens. Each opens by itself, first first, when a bug space closes, goes quiet or ready.",
            BugLineModel.why(BugLine(cap = 4, atWork = 2, full = "9 sessions live on this Mac, the towers' included, at most 8 before a bug space opens")),
        )
    }

    @Test fun pausedItSaysSoAndWhatStillHoldsItAfterPlay() {
        val paused = BugLine(cap = 4, atWork = 2, full = "the bug queue is paused", paused = true, pausedAt = 5, queued = listOf(f12, f14))
        assertEquals("Waiting for a bug space · 2 · paused", BugLineModel.head(paused))
        assertEquals("Play", BugLineModel.toggle(paused))
        assertEquals("Paused: no bug space opens by itself until you press Play. Bug spaces at work go on.", BugLineModel.why(paused))
        // Something besides the pause holds it: said, so Play isn't a surprise.
        assertEquals(
            "Paused: no bug space opens by itself until you press Play. After that it still waits: 9 sessions live on this Mac, the towers' included, at most 8 before a bug space opens.",
            BugLineModel.why(paused.copy(roomFull = "9 sessions live on this Mac, the towers' included, at most 8 before a bug space opens")),
        )
        // Nothing in line, still paused: the line shows, so Play stays at hand.
        assertEquals("Bug queue · paused", BugLineModel.head(paused.copy(queued = emptyList())))
        // Playing: Pause, and the words as before.
        val playing = paused.copy(paused = false, pausedAt = 0, full = null)
        assertEquals("Pause", BugLineModel.toggle(playing))
        assertEquals("Waiting for a bug space · 2", BugLineModel.head(playing))
        assertEquals("Bug queue paused: no bug space opens by itself until you press Play.", BugLineModel.pausedSaid(true))
        assertEquals("Bug queue plays again: the first opens at the tower's next look.", BugLineModel.pausedSaid(false))
        assertEquals("This tower can't pause its bug queue yet: update the tower on the Mac.", BugLineModel.pauseFailed(true, TowerApiException(404, "not_found", "no route")))
    }

    @Test fun eachRowSaysWhereItWasFoundAndHowLongItWaited() {
        assertEquals("from checkout · f12 · just now · found 2× more", BugLineModel.row(f12, now = 30_000))
        assertEquals("from checkout · f12 · waiting 14m · found 2× more", BugLineModel.row(f12, now = 14 * min))
        assertEquals("from search · f14 · waiting 2h 5m", BugLineModel.row(f14, now = 125 * min))
        assertEquals("from search · f14 · waiting 3d", BugLineModel.row(f14, now = 3 * 24 * 60 * min + 7 * min))
        // No space known: its id first.
        assertEquals("f9 · waiting 1m", BugLineModel.row(WaitingFinding(place = 3, id = "f9", queuedAt = 0), now = min))
        // A clock behind the tower's: never "waiting -1m".
        assertEquals("from search · f14 · just now", BugLineModel.row(f14.copy(queuedAt = 10 * min), now = 9 * min))
    }

    @Test fun firstForOneNotFirstOrSkippedAndWhyItDidntOpen() {
        assertFalse("the first in line is first already", BugLineModel.showsFirst(f12))
        assertTrue(BugLineModel.showsFirst(f14))
        // Its turn skipped until bumped: First even at the front.
        assertTrue(BugLineModel.showsFirst(f12.copy(stuck = true)))
        assertNull(BugLineModel.trouble(f12))
        assertEquals("Didn't open last time: no session started", BugLineModel.trouble(f14.copy(error = "no session started", tries = 1)))
        assertEquals("Didn't open three times, so it waits for First: no session started", BugLineModel.trouble(f14.copy(error = "no session started", tries = 3, stuck = true)))
        assertEquals("Didn't open three times, so it waits for First.", BugLineModel.trouble(f14.copy(stuck = true)))
    }

    @Test fun whatFirstAndDropSay() {
        assertEquals("f14 is first in line: its space opens next.", BugLineModel.moved(FindingMove.First, f14))
        assertEquals("Dropped f14: its space won't open. `tower finding bump f14` on the Mac brings it back.", BugLineModel.moved(FindingMove.Drop, f14))
        assertEquals("f14 isn't in line any more: its space opened, or it was dropped.", BugLineModel.failed(f14, TowerApiException(409, "not_in_line", "f14 isn't in line")))
        assertEquals("The tower doesn't know f14 any more.", BugLineModel.failed(f14, TowerApiException(404, "no_finding", "no finding f14")))
        assertEquals("The tower didn't take f14 as a finding's id.", BugLineModel.failed(f14, TowerApiException(400, "bad_finding", "a finding looks like f12")))
        assertTrue(BugLineModel.failed(f14, UnreachableException("Can't reach the Mac.", null)).startsWith("Couldn't move f14: "))
    }
}
