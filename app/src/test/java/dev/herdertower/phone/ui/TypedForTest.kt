package dev.herdertower.phone.ui

import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionBack
import dev.herdertower.phone.api.DecisionOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TypedForTest {
    private val card = Decision(id = "d1", kind = "question", title = "Which green for the shelf?", titleFull = "Which green for the shelf?", options = listOf(DecisionOption("Moss", pick = true), DecisionOption("Pine")))
    private val other = card.copy(title = "Take the shelf down?", titleFull = "Take the shelf down?")

    @Test fun anotherQuestionIsShownAndTakesTheWordsOnlyAfterAMoment() {
        val t = TypedFor(card, 0)
        assertFalse(t.look(card, 100).changed)
        val now = t.look(other, 10_000)
        assertTrue(now.changed)
        assertEquals("Take the shelf down?", now.shown.title)
        assertFalse("a press meant for the one before", now.counts(10_000 + STILL_MS - 1))
        assertTrue(now.counts(10_000 + STILL_MS))
        assertEquals("seen once, it stays so", now, t.look(other, 20_000))
        assertEquals("The question has changed:", TypedFor.notice(now, refused = false))
        assertEquals("Nothing sent: the question has changed.", TypedFor.notice(now, refused = true))
        assertTrue("asked again after it was over", t.look(other.copy(again = DecisionBack(atMs = 5)), 30_000).since == 30_000L)
    }

    @Test fun moreWordsOrOtherAnswersToTheSameQuestionChangeNothing() {
        val t = TypedFor(card, 0)
        for (d in listOf(card.copy(summary = "Both are in stock."), card.copy(options = listOf(DecisionOption("Mint"))), card.copy(title = "The shelf's green", asked = card.title))) {
            val now = t.look(d, 5_000)
            assertFalse(now.changed)
            assertEquals("Which green for the shelf?", now.shown.title)
            assertTrue(now.counts(5_001))
        }
    }

    @Test fun aCardThatLeftTheQueueTakesNoWordsUntilItIsBack() {
        val t = TypedFor(card, 0)
        assertFalse("one that never was in it (on hold) hasn't left it", t.look(null, 100).gone)
        t.look(card, 200)
        val gone = t.look(null, 5_000)
        assertTrue(gone.gone)
        assertFalse("Send has become Copy just now", gone.counts(5_100))
        assertEquals("Nothing sent: this has left your queue.", TypedFor.notice(gone, refused = true))
        assertEquals("Copied. This has left your queue.", TypedFor.notice(gone, refused = true, copied = true))
        assertEquals(gone, t.look(null, 9_000))
        val back = t.look(card, 10_000)
        assertFalse(back.gone)
        assertFalse(back.changed)
        assertFalse(back.counts(10_100))
        assertTrue(t.look(null, 11_000).gone)
        assertTrue("back as another question", t.look(other, 12_000).let { it.changed && !it.gone })
    }
}
