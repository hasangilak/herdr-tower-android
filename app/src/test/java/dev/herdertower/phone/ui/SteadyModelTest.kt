package dev.herdertower.phone.ui

import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionBack
import dev.herdertower.phone.api.DecisionOption
import dev.herdertower.phone.api.DecisionPr
import dev.herdertower.phone.api.Scores
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** An open card keeps its height and its answers' places: words that come late wait, what changes the question doesn't. */
class SteadyModelTest {
    private val card = Decision(id = "a", kind = "question", title = "Which green?", options = listOf(DecisionOption("Green 1", pick = true), DecisionOption("Green 2")))

    @Test fun wordsThatComeLateWait() {
        val now = card.copy(summary = "Two are readable on wood.", titleFull = "Which green for the shelf labels?", options = listOf(DecisionOption("Green 1", "It is what the others have", true), DecisionOption("Green 2", "Later")))
        assertFalse(SteadyModel.asksAnew(card, now))
        assertEquals("nothing on it changes", card, SteadyModel.keep(card, now))
        assertEquals("and its answers are the same ones", SteadyModel.asks(card, emptyMap(), null), SteadyModel.asks(SteadyModel.keep(card, now), emptyMap(), null))
    }

    @Test fun whatIsTrueNowIsNeverHeldBack() {
        val now = card.copy(summary = "Late", error = "the dialog moved on", state = "answering")
        val shown = SteadyModel.keep(card, now)
        assertEquals("the dialog moved on" to "answering", shown.error to shown.state)
        assertEquals("", shown.summary)
        val merge = Decision(id = "m", kind = "merge", title = "Merge #1", prs = listOf(DecisionPr(repo = "o/shop", number = 1, checks = "pass")))
        val failed = merge.copy(prs = listOf(merge.prs.single().copy(checks = "fail", summary = "What it does")))
        assertEquals("fail" to "", SteadyModel.keep(merge, failed).prs.single().let { it.checks to it.summary })
        assertNotEquals("a press meant for it as it was doesn't count", SteadyModel.asks(merge, emptyMap(), null), SteadyModel.asks(SteadyModel.keep(merge, failed), emptyMap(), null))
    }

    @Test fun anotherQuestionShowsAtOnce() {
        assertTrue("other answers", SteadyModel.asksAnew(card, card.copy(options = listOf(DecisionOption("Blue", pick = true), DecisionOption("Green 2")))))
        assertTrue("another pick: another order", SteadyModel.asksAnew(card, card.copy(options = listOf(DecisionOption("Green 1"), DecisionOption("Green 2", pick = true)))))
        assertTrue("other words", SteadyModel.asksAnew(card, card.copy(title = "Which blue?")))
        assertTrue("asked again", SteadyModel.asksAnew(card, card.copy(again = DecisionBack(atMs = 5))))
        assertTrue("found risky meanwhile", SteadyModel.asksAnew(card, card.copy(scores = Scores(risk = "high"))))
        assertTrue("another card", SteadyModel.asksAnew(card, card.copy(id = "b")))
    }
}
