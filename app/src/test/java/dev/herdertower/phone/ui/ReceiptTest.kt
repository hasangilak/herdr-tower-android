package dev.herdertower.phone.ui

import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionHold
import dev.herdertower.phone.api.DecisionsApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptTest {
    private var now = 10_000L
    private val place = Place { now }.apply { high = 640 }
    private val a = Decision(id = "a", kind = "question", title = "Which green?")
    private val b = Decision(id = "b", kind = "question", title = "Keep the map?")

    private fun turn(focus: Decision?, vararg open: Decision, current: Boolean = true, picked: Boolean = false, own: Boolean = false) =
        place.turn(focus, current, picked, { id -> open.any { it.id == id } }, { own })

    /** [a] has been open for a while. */
    private fun reading() {
        assertNull(turn(a, a, b))
        now += 5_000
        assertNull(turn(a, a, b))
    }

    @Test fun afterTheUsersOwnDoingTheNextOneStandsThereAtOnce() {
        reading()
        assertNull(turn(b, b, own = true))
        now += 5_000
        assertEquals("and is said itself when it is settled elsewhere", "b", turn(null)?.d?.id)
    }

    @Test fun aCardSettledElsewhereLeavesItsPlaceForAMoment() {
        reading()
        val g = turn(b, b)
        assertEquals("a", g?.d?.id)
        assertEquals("as high as the card was", 640, g?.high)
        now += Place.SAID_MS - 1
        assertNotNull(turn(b, b))
        now += 1
        assertNull(turn(b, b))
    }

    /** The queue can come without the card before the answer to "put it away" does. */
    @Test fun whatTurnsOutToBeTheUsersOwnMakesWayAtOnce() {
        reading()
        assertNotNull(turn(b, b))
        now += 60
        assertNull(turn(b, b, own = true))
        assertNull(turn(b, b))
    }

    @Test fun theLastCardIsSaidToo() {
        reading()
        assertEquals("a", turn(null)?.d?.id)
        now += Place.SAID_MS
        assertNull(turn(null))
    }

    /** Undo for the card before stands beside the place: that this one is settled elsewhere doesn't move it. */
    @Test fun thePlaceStaysAsHighWhileUndoIsOnOffer() {
        reading()
        assertNull(turn(b, b, own = true))
        place.high = 480
        assertEquals("the next one stands as high as it is", 0, place.keeps("a"))
        now += 1_000
        assertEquals("b", turn(null)?.d?.id)
        assertEquals(480, place.keeps("a"))
        now += Place.SAID_MS
        assertNull(turn(null))
        assertEquals("nothing comes after it", 480, place.keeps("a"))
        assertEquals("sent, or taken back", 0, place.keeps(null))
        assertEquals("another answer's", 0, place.keeps("b"))
    }

    @Test fun aPickedCardComesAtOnce() {
        reading()
        assertNull("the user asked for it", turn(b, a, b, picked = true))
        now += 5_000
        assertEquals("and gets its own when it is over", "b", turn(a, a)?.d?.id)
        assertNull("picked while that is said", turn(a, a, picked = true))
    }

    @Test fun undoBringsTheCardBackAtOnce() {
        reading()
        assertNull(turn(b, b, own = true))
        now += 200
        assertNull(turn(a, a, b, picked = true))
    }

    @Test fun nothingIsSaidOfWhatWentWhileTheUserWasAway() {
        reading()
        place.leave()
        assertNull(turn(b, b))
        // Back, and for a frame the old list is still there.
        place.leave()
        now += 60_000
        assertNull(turn(b, b))
        now += 30
        assertNull(turn(null))
    }

    @Test fun norOfWhatWentWithoutAConnection() {
        reading()
        assertNull(turn(a, a, b, current = false))
        now += 60_000
        assertNull("the first list of the new connection hasn't got it", turn(b, b))
    }

    @Test fun whatNobodyHadTimeToReadIsNoNews() {
        assertNull(turn(a, a, b))
        now += STILL_MS - 1
        assertNull(turn(b, b))
    }

    @Test fun oneAfterTheOtherIsSaidOnlyOnce() {
        reading()
        assertEquals("a", turn(b, b)?.d?.id)
        now += 300
        assertEquals("the next one went before it was seen", "a", turn(null)?.d?.id)
        now += Place.SAID_MS
        assertNull(turn(null))
    }

    private fun said(d: Decision, there: Decision? = null, over: Decision? = null, merged: Boolean = false) = ReceiptModel.became(d, there, over, merged)
    private fun over(state: String, by: String = "", answer: String = "") = Decision(id = "a", state = state, by = by, answer = answer)

    @Test fun whoElseClosedItIsSaid() {
        assertEquals("Answered on your Mac: Green 2", said(a, over = over("answered", "mac", "Green 2")))
        assertEquals("Answered on a phone: Green 2", said(a, over = over("answered", "phone:p1", "Green 2")))
        assertEquals("The tower answered: Green 2", said(a, over = over("answered", "tower-shop", " Green\n2 ")))
        assertEquals("Answered", said(a, over = over("answered")))
        assertEquals("Put away", said(a, over = over("dismissed", "mac")))
        assertEquals("Not needed any more", said(a, over = over("stopped")))
        assertEquals("Answered on your Mac: Green 2", said(a, there = over("answering", "mac", "Green 2")))
        assertEquals("On hold", said(a, there = a.copy(hold = DecisionHold(by = "mac"))))
        assertEquals("Its space is muted now", said(a, there = a.copy(muted = true)))
    }

    @Test fun aMergeSaysMerged() {
        val m = Decision(id = "a", kind = "merge")
        assertEquals("Merged", said(m, over = over("stopped"), merged = true))
        assertEquals("Not ready to merge any more", said(m, over = over("stopped")))
    }

    /** A tower that doesn't say what closed a card. */
    @Test fun anOlderTowerOnlyTakesItAway() = assertEquals("Not open any more", said(a))

    @Test fun whatClosedIsReadFromTheEvent() {
        val r = DecisionsApi.event("""{"count":0,"decisions":[],"over":[{"id":"a","state":"answered","by":"phone:p1","answer":"Green 1","closed_ms":7}]}""")
        assertEquals(over("answered", "phone:p1", "Green 1"), r?.over?.single())
        assertNull("one that doesn't say", DecisionsApi.event("""{"count":0,"decisions":[]}""")?.over)
    }

    /** What an answer is drawn with goes by its own time: a move, other words or a new card start it again. */
    @Test fun anAnswerSaysWhenItsTimeStartsAgain() {
        val stage = object : Stage() {}
        var again = 0
        val s = Still(stage) { now }.apply { onAgain = { again++ } }
        s.shows("a", "Green 1", true)
        s.stands(50, 1_000, 120, 120)
        assertEquals(1, again)
        assertEquals(STILL_MS, s.left())
        now += STILL_MS
        assertEquals(0, s.left())
        assertTrue(s.press() is Press.Counts)
        s.stands(50, 900, 120, 120)
        assertEquals(2, again)
        assertFalse(s.press() is Press.Counts)
        now += STILL_MS
        assertEquals(0, s.left())
        stage.cleared(now)
        assertEquals("a menu over it closed: it waits as long as a press does", STILL_MS, s.left())
        assertFalse(s.press() is Press.Counts)
    }
}
