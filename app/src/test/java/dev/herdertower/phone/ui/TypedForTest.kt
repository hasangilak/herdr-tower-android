package dev.herdertower.phone.ui

import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionBack
import dev.herdertower.phone.api.DecisionOption
import dev.herdertower.phone.ui.TypedFor.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TypedForTest {
    private val card = Decision(id = "d1", kind = "question", title = "Which green for the shelf?", titleFull = "Which green for the shelf?", options = listOf(DecisionOption("Moss", pick = true), DecisionOption("Pine")))
    private val other = card.copy(title = "Take the shelf down?", titleFull = "Take the shelf down?")

    @Test fun anotherQuestionIsShownAndTakesTheWordsOnlyAfterItWasRead() {
        val t = TypedFor(card, 0)
        assertTrue("the one it opened with was read on its card", t.look(card, 100).counts(STILL_MS, readMs = null))
        val now = t.look(other, 10_000)
        assertEquals(Turn.Another, now.turn)
        assertEquals("Take the shelf down?", now.question)
        assertFalse("its end wasn't in view", now.counts(20_000, readMs = null))
        assertFalse("a press meant for the one before", now.counts(10_100 + STILL_MS - 1, readMs = 10_100))
        assertTrue(now.counts(10_100 + STILL_MS, readMs = 10_100))
        assertEquals("seen once, it stays so", now, t.look(other, 20_000))
        assertEquals("The question has changed:", TypedFor.notice(now, refused = false))
        assertEquals("Nothing sent: the question has changed.", TypedFor.notice(now, refused = true))
    }

    @Test fun aLongOneStandsThereWhole() {
        val whole = "Should the summer prices go on the shelf labels tonight, or do we wait until the new card reader was tried in both shops for a week?"
        val now = TypedFor(card, 0).look(card.copy(title = whole.take(100) + "…", titleFull = whole), 5_000)
        assertEquals(whole, now.question)
        // With what was asked first beside it, too.
        assertEquals(whole, TypedFor(card, 0).look(card.copy(title = whole.take(100) + "…", titleFull = whole, asked = whole), 5_000).question)
    }

    @Test fun theSameQuestionSaysWhatIsNewAboutIt() {
        val again = TypedFor(card, 0).look(card.copy(again = DecisionBack(atMs = 5)), 30_000)
        assertEquals(Turn.Again, again.turn)
        assertEquals("It is asked again:", TypedFor.notice(again, refused = false))
        // A question of theirs on it that reached nobody asks nothing again.
        val asked = AskedBack(1, "is it dry?", 3)
        val lost = TypedFor(card.copy(askedBack = listOf(asked), again = DecisionBack("Waiting for the answer to \"is it dry?\", asked", 3)), 0)
            .look(card.copy(askedBack = listOf(asked.copy(unreached = "no tower")), again = DecisionBack("Your question \"is it dry?\" reached nobody (no tower). Asked", 40)), 30_000)
        assertFalse("nothing stands above the words", lost.changed)
        assertTrue("a press counts", lost.counts(30_000, readMs = null))
        // Another text behind the same question: only its card shows that, so nothing goes out from here.
        val text = TypedFor(card.copy(detail = "Both are in stock."), 0).look(card.copy(detail = "Only pine is in stock."), 30_000)
        assertEquals(Turn.Text, text.turn)
        assertFalse(text.sends)
        assertTrue("to the card, once it stood there", text.counts(30_000 + STILL_MS, readMs = null))
        assertEquals("This has changed. Look at the card.", TypedFor.notice(text, refused = false))
    }

    @Test fun moreWordsOrOtherAnswersToTheSameQuestionChangeNothing() {
        val t = TypedFor(card, 0)
        for (d in listOf(card.copy(summary = "Both are in stock."), card.copy(options = listOf(DecisionOption("Mint"))), card.copy(title = "The shelf's green", asked = card.title))) {
            val now = t.look(d, 5_000)
            assertFalse(now.changed)
            assertEquals("Which green for the shelf?", now.question)
            assertTrue(now.counts(5_001, readMs = null))
        }
    }

    @Test fun aCardThatLeftTheQueueTakesNoWordsUntilItIsBack() {
        val t = TypedFor(card, 0)
        assertFalse("one that never was in it (on hold) hasn't left it", t.look(null, 100).gone)
        t.look(card, 200)
        val gone = t.look(null, 5_000)
        assertTrue(gone.gone)
        assertFalse(gone.sends)
        assertFalse("Send has become Copy just now", gone.counts(5_100, readMs = null))
        assertEquals("Nothing sent: this has left your queue.", TypedFor.notice(gone, refused = true))
        assertEquals("Copied. This has left your queue.", TypedFor.notice(gone, refused = true, copied = true))
        assertEquals(gone, t.look(null, 9_000))
        val back = t.look(card, 10_000)
        assertFalse(back.gone)
        assertFalse(back.changed)
        assertFalse(back.counts(10_100, readMs = null))
        assertTrue(t.look(null, 11_000).gone)
        assertTrue("back as another question", t.look(other, 12_000).let { it.changed && !it.gone })
    }

    /** Undo opens the field again; its card was answered on the Mac meanwhile. */
    @Test fun openedByUndoForACardThatIsOverItOffersACopyAtOnce() {
        assertTrue(TypedFor(card, 0, listed = true).look(null, 0).gone)
    }
}
