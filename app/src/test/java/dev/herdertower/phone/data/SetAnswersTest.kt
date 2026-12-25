package dev.herdertower.phone.data

import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionBack
import dev.herdertower.phone.api.Question
import dev.herdertower.phone.api.QuestionTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetAnswersTest {
    private val tabs = listOf(QuestionTab("Beds", "Which bed?"), QuestionTab("Paths", "What goes on the paths?"))
    private fun q(id: String, replaces: String? = null, status: String = "open") = Question(id = id, title = "2 questions", tabs = tabs, status = status, replaces = replaces)
    private val card = Decision(id = "d1", questionId = "q1", space = "garden")
    private val typed = SetDraft(tabs, mapOf(0 to setOf(1), 1 to emptySet()), mapOf(0 to "", 1 to "Bark by the shed"))
    /** On the page of the open set q1, with a pick and words of the user's. */
    private fun begun() = SetAnswers().apply { listed(listOf(q("q1")), 0); keep(q("q1"), typed, card) }
    private fun SetAnswers.go() = sending("q1", "Bark by the shed", q("q1"), card)
    private fun SetAnswers.gone(at: Long = 10) = listed(emptyList(), at)
    private fun SetAnswers.left() = view().left.map { it.fate to it.words }
    private val words = "Bark by the shed"

    @Test fun whatIsLeftSaysWhatBecameOfIt() {
        // (What happened to the answer, the set gone from the list before or after it, and what the row says then.)
        fun row(vararg does: SetAnswers.() -> Unit) = begun().apply { does.forEach { it() } }.left()
        val sent: SetAnswers.() -> Unit = { go() }
        val over: SetAnswers.() -> Unit = { gone() }
        val refused: SetAnswers.() -> Unit = { failed("q1", known = true, over = false, 5) }
        val broke: SetAnswers.() -> Unit = { failed("q1", known = false, over = false, 5) }
        val itIsIn: SetAnswers.() -> Unit = { wentIn("q1", 5_000) }
        assertEquals("typed, and answered on the Mac", listOf(Fate.Begun to words), row(over))
        assertEquals("nobody knows yet", emptyList<Any>(), row(sent, over))
        for ((what, does, fate) in listOf(Triple("in", itIsIn, null), Triple("refused", refused, Fate.Refused), Triple("broke", broke, Fate.Unknown))) {
            val want = listOfNotNull(fate?.let { it to words })
            assertEquals("$what, then gone", want, row(sent, does, over))
            assertEquals("gone, then $what", want, row(sent, over, does))
        }
        assertEquals("still open: its page has them", emptyList<Any>(), row(sent, refused))
        assertEquals("garden", begun().apply { gone() }.view().left.single().space)
    }

    /** The tower is asked once: a set whose reply never came, and one refused because it was answered already. */
    @Test fun whatNobodyKnowsTheTowerIsAsked() {
        fun asked(known: Boolean, over: Boolean) = begun().apply { go(); failed("q1", known, over, 5) }
        for ((known, over, otherwise) in listOf(Triple(false, false, Fate.Unknown), Triple(true, true, Fate.Refused))) {
            assertTrue("it is open", asked(known, over).asks().isEmpty())
            for ((says, fate) in listOf(true to null, false to Fate.Refused, null to otherwise)) {
                val s = asked(known, over).apply { gone() }
                assertEquals(listOf(SetAnswers.Ask("q1", "d1", words, emptySet(), listOf("Beds", "Which bed?", "Paths", "What goes on the paths?"), 10)), s.asks())
                assertEquals(Fate.Asking, s.view().fate("q1"))
                assertTrue("nothing is said meanwhile", s.left().isEmpty())
                s.told("q1", says)
                assertEquals("$known $says", listOfNotNull(fate?.let { it to words }), s.left())
                s.gone(20)
                assertTrue("once", s.asks().isEmpty())
            }
        }
        assertTrue("a plain refusal is known", asked(known = true, over = false).apply { gone() }.asks().isEmpty())
    }

    /** Which questions stood on the card when the answer went: one that came by a first try whose reply was lost isn't among them. */
    @Test fun theQuestionsOnTheCardAreThoseBeforeTheAnswer() {
        fun with(vararg n: Int) = card.copy(askedBack = n.map { AskedBack(it, "Is bark dear?") })
        fun SetAnswers.lost(vararg n: Int, say: String = words) = apply { sending("q1", say, q("q1"), with(*n)); failed("q1", known = false, over = false, atMs = 5) }
        fun SetAnswers.asked() = apply { gone() }.asks().single().asked
        assertEquals(setOf(1), begun().lost(1).asked())
        assertEquals("the same once more", setOf(1), begun().lost(1).lost(1, 2).asked())
        assertEquals("other words", setOf(1, 2), begun().lost(1).lost(1, 2, say = "Gravel").asked())
    }

    /** Sent again after a lost reply, and refused then: the first one may be what closed it. */
    @Test fun aLaterRefusalDoesNotSettleTheFirstTry() {
        val s = begun().apply { go(); failed("q1", known = false, over = false, 5); go(); failed("q1", known = true, over = false, 6); gone() }
        assertEquals(1, s.asks().size)
        s.told("q1", null)
        assertEquals(listOf(Fate.Unknown to words), s.left())
        // Written anew: that was never sent.
        val t = begun().apply { go(); failed("q1", known = false, over = false, 5); keep(q("q1"), typed.copy(words = mapOf(1 to "Gravel")), card); gone() }
        assertEquals(listOf(Fate.Begun to "Gravel"), t.left())
        t.asks()
        t.told("q1", true)
        assertEquals("also when the first is in", listOf(Fate.Begun to "Gravel"), t.left())
    }

    /** An id is made of the question's words: asked again, it is the same. */
    @Test fun theSameQuestionAskedAgainStartsAnew() {
        val s = begun().apply { gone(); listed(listOf(q("q1")), 20) }
        val d = s.draft("q1")!!
        assertEquals("a pick answers nothing any more", emptyMap<Int, Set<Int>>(), d.picks)
        assertEquals(mapOf(1 to words), d.words)
        assertEquals(setOf(1), d.unread)
        assertTrue("its page has them again", s.left().isEmpty())
        // Its answer was in: nothing of it is left, and the page doesn't close by itself.
        val t = begun().apply { go(); wentIn("q1", 5_000); gone(); listed(listOf(q("q1")), 20) }
        assertNull(t.draft("q1"))
        assertEquals(Fate.Begun, t.view().fate("q1"))
        t.gone(30)
        assertTrue(t.left().isEmpty())
    }

    /** Its answer is in, and an older list still has it; much later it can be answered again, and nobody says "not sent". */
    @Test fun aSetThatStaysOpenAfterItsAnswerCanBeAnsweredAgain() {
        val s = begun().apply { go(); wentIn("q1", 5_000); listed(listOf(q("q1")), 4_000) }
        assertEquals(Fate.In, s.view().fate("q1"))
        s.listed(listOf(q("q1", status = "queued")), 6_000)
        assertEquals("it waits for its session", Fate.In, s.view().fate("q1"))
        s.listed(listOf(q("q1")), 6_000)
        assertEquals(Fate.Unknown, s.view().fate("q1"))
        assertEquals("what was picked", setOf(1), s.draft("q1")!!.picks[0])
        s.gone(7_000)
        assertEquals("the tower knows", 1, s.asks().size)
    }

    @Test fun aSetReadAgainTakesEverythingAlong() {
        val s = begun()
        s.listed(listOf(q("q1"), q("q2", "q1")), 1)
        s.listed(listOf(q("q3", "q2")), 2)
        // (The page never saw q2.)
        assertEquals("q3", s.now("q1"))
        assertEquals(words, s.draft("q1")!!.words[1])
        assertTrue(s.left().isEmpty())
        // An answer to an old id is the new one's: also when it was read again on the way.
        s.sending("q1", words, q("q1"), card)
        s.listed(listOf(q("q4", "q3")), 3)
        s.wentIn("q1", 5_000)
        assertEquals(Fate.In, s.view().fate("q4"))
        s.gone(4)
        assertTrue(s.left().isEmpty())
        // The new one after a list with neither: not asked anew.
        val t = begun().apply { gone(); listed(listOf(q("q2", "q1")), 20) }
        assertEquals(setOf(1), t.draft("q2")!!.picks[0])
    }

    /** Read as q2 and back again as q1: ids come again, and there is an end to following them. */
    @Test fun anIdThatComesAgainGoesNowhere() {
        val s = begun()
        s.listed(listOf(q("q2", "q1")), 1)
        s.listed(listOf(q("q1", "q2")), 2)
        assertEquals("q1", s.now("q1"))
        assertEquals("q1", s.now("q2"))
        assertEquals(words, s.draft("q2")!!.words[1])
        s.listed(listOf(q("q2"), q("q1")), 3)
        assertEquals("two of their own", "q2", s.now("q2"))
    }

    @Test fun putAwayOrAnsweredOnItsCardNothingIsLeft() {
        assertTrue(begun().apply { putAway("q1"); gone() }.left().isEmpty())
        val refused = begun().apply { go(); failed("q1", known = true, over = false, 5) }
        assertTrue("not of an answer from before either", refused.apply { wentIn("q1", 60_000, card); gone() }.left().isEmpty())
        // On the card, and that was a question: what was begun on the page is there.
        val asked = begun().apply { wentIn("q1", 60_000, card) }
        assertTrue(asked.cameBack("q1", DecisionBack("You asked", 7), listOf(AskedBack(1, "is it dear?", 6))))
        assertEquals(words, asked.draft("q1")!!.words[1])
        assertEquals(Fate.Begun, asked.view().fate("q1"))
        // Copied: gone. While the set is open that means nothing.
        assertTrue(begun().apply { gone(); done("q1") }.left().isEmpty())
        assertEquals(words, begun().apply { done("q1") }.draft("q1")!!.words[1])
        assertTrue(begun().apply { keep(q("q1"), null, card); gone() }.left().isEmpty())
    }

    /** The tower puts the words of several fields into one text: which of them asked something nobody knows, so all stay. */
    @Test fun wordsThatWereAQuestionAreUsedUpOnlyWhenTheyAreAll() {
        val again = DecisionBack("Waiting for the answer to …", 7)
        val one = begun().apply { go(); wentIn("q1", 60_000) }
        assertFalse("nothing new on its card", one.cameBack("q1", card.again, emptyList()))
        assertTrue(one.cameBack("q1", again, listOf(AskedBack(1, "Bark  by the shed", 6))))
        assertNull(one.draft("q1")!!.words[1])
        assertEquals("what was picked", setOf(1), one.draft("q1")!!.picks[0])
        val both = begun().apply {
            keep(q("q1"), typed.copy(words = mapOf(0 to "The long one", 1 to words), own = setOf(0, 1)), card)
            sending("q1", "The long one\n\n$words", q("q1"), card)
            wentIn("q1", 60_000)
            cameBack("q1", again, listOf(AskedBack(1, "The long one\n$words", 6)))
        }
        assertEquals(mapOf(0 to "The long one", 1 to words), both.draft("q1")!!.words)
        // Only its reply was lost, and it was a question.
        val lost = begun().apply { go(); failed("q1", known = false, over = false, 5) }
        assertTrue(lost.cameBack("q1", again, listOf(AskedBack(1, words, 6))))
        assertNull(lost.draft("q1")!!.words[1])
    }

    /** The tower lists the set as open first and replies to the Undo then: that is the usual order. */
    @Test fun theListOfWhatIsTakenBackCanComeFirst() {
        for (over in listOf(true, false)) {
            fun waits() = begun().apply { go(); wentIn("q1", 60_000); if (over) gone() }
            val s = waits().apply { takingBack("q1", true); listed(listOf(q("q1")), 90_000) }
            assertEquals("over: $over", typed, s.draft("q1"))
            assertEquals(Fate.Begun, s.view().fate("q1"))
            s.apply { takingBack("q1", false); takenBack("q1"); listed(listOf(q("q1")), 90_001) }
            assertEquals(typed, s.draft("q1"))
            assertTrue("nothing to ask about", s.apply { gone(90_002) }.asks().isEmpty())
            assertEquals("only begun again", listOf(Fate.Begun to words), s.left())
            // Too late for an Undo: asked once more later, it starts anew.
            val late = waits().apply { takingBack("q1", true); takingBack("q1", false); gone(); listed(listOf(q("q1")), 90_000) }
            assertNull(late.draft("q1"))
        }
    }

    /** An Undo whose reply is lost, though the tower did it: the words are there once the set is, to be read first. */
    @Test fun anUndoNobodyKnowsAboutKeepsTheWords() {
        val s = begun().apply { go(); wentIn("q1", 60_000); gone(); takingBack("q1", true); maybeTakenBack("q1"); listed(listOf(q("q1")), 90_000) }
        assertEquals(words, s.draft("q1")!!.words[1])
        assertEquals("what was picked answers nothing by itself", emptyMap<Int, Set<Int>>(), s.draft("q1")!!.picks)
        assertEquals(setOf(1), s.draft("q1")!!.unread)
        assertEquals(Fate.Begun, s.view().fate("q1"))
        // It is that Undo's only: answered, over and asked once more, nothing is left.
        assertNull(s.apply { go(); wentIn("q1", 95_000); gone(100_000); listed(listOf(q("q1")), 110_000) }.draft("q1"))
        // It never left the list.
        val there = begun().apply { go(); wentIn("q1", 60_000); takingBack("q1", true); maybeTakenBack("q1"); listed(listOf(q("q1")), 20) }
        assertEquals(typed to Fate.Begun, there.draft("q1") to there.view().fate("q1"))
    }

    /** The list came first, and it was answered again before the Undo's reply: that reply is about the answer before. */
    @Test fun aLateReplyToAnUndoLeavesTheNextAnswerAlone() {
        val s = begun().apply { go(); wentIn("q1", 60_000); gone(); takingBack("q1", true); listed(listOf(q("q1")), 90_000) }
        assertTrue(s.goesBack("q1"))
        s.go()
        assertFalse(s.goesBack("q1"))
        s.maybeTakenBack("q1")
        assertEquals(Fate.Sending, s.view().fate("q1"))
        s.apply { wentIn("q1", 200_000); listed(listOf(q("q1")), 91_000) }
        assertEquals("open for a moment longer on the list", Fate.In, s.view().fate("q1"))
    }

    /** An answer whose reply was lost is found waiting while the user takes it back: that news is about the same answer, and the Undo still counts. */
    @Test fun anUndoCountsAlsoWhenItsAnswerIsFoundMeanwhile() {
        val s = begun().apply { go(); failed("q1", known = false, over = false, 5); gone(); takingBack("q1", true); wentIn("q1", 60_000, card) }
        assertTrue(s.goesBack("q1"))
        s.apply { takenBack("q1"); listed(listOf(q("q1")), 70_000) }
        assertEquals(typed, s.draft("q1"))
        // Answered again on its card, before the reply to the Undo: that is another answer.
        val next = begun().apply { go(); wentIn("q1", 60_000); takingBack("q1", true); listed(listOf(q("q1")), 20); answeredAgain("q1"); wentIn("q1", 200_000, card) }
        assertFalse(next.goesBack("q1"))
        assertEquals(Fate.In, next.apply { maybeTakenBack("q1"); listed(listOf(q("q1")), 30) }.view().fate("q1"))
    }

    /** Why the tower refused an answer is on its next list no more, and the page says it still. */
    @Test fun theReasonStaysUntilTheNextTry() {
        fun SetAnswers.why() = view().note("q1").why
        val s = begun().apply { go(); failed("q1", known = true, over = false, 5, why = "beds is typing"); listed(listOf(q("q1")), 6) }
        assertEquals("beds is typing", s.why())
        assertEquals("read again under another id", "beds is typing", s.apply { listed(listOf(q("q2", replaces = "q1")), 7) }.why())
        assertNull(s.apply { sending("q2", words, q("q2"), card) }.why())
        assertNull("no reason of the tower's", begun().apply { go(); failed("q1", known = false, over = false, 5, why = TowerSession.UNSURE) }.why())
        // One it had confirmed.
        val open = begun().apply { go(); wentIn("q1", 100); listed(listOf(q("q1")), 200) }
        assertEquals(Fate.Unknown to SetNote(reopened = true), open.view().let { it.fate("q1") to it.note("q1") })
        assertEquals(SetNote(), open.apply { go() }.view().note("q1"))
    }

    /** Undo while the answer waits for its session's turn: the set comes again, as it was. */
    @Test fun takenBackItIsAllThereAgain() {
        val s = begun().apply { go(); wentIn("q1", 60_000); gone(); takenBack("q1") }
        s.listed(listOf(q("q1")), 20)
        assertEquals(setOf(1), s.draft("q1")!!.picks[0])
        assertEquals(words, s.draft("q1")!!.words[1])
        assertTrue(s.draft("q1")!!.unread.isEmpty())
        // The next time it is asked, that doesn't count any more.
        s.apply { gone(30); listed(listOf(q("q1")), 40) }
        assertEquals(setOf(1), s.draft("q1")!!.unread)
    }

    @Test fun oneOfTheTowersAnswersIsNotLeftBehind() {
        val s = begun().apply { keep(q("q1"), typed.copy(own = emptySet()), card); gone() }
        assertTrue(s.left().isEmpty())
    }

    @Test fun anotherTowerStartsWithNothing() {
        val s = begun().apply { gone(); clear() }
        assertEquals(SetAnswers.View(), s.view())
    }
}
