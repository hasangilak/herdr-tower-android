package dev.herdertower.phone.ui

import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionBack
import dev.herdertower.phone.api.DecisionOption
import dev.herdertower.phone.api.DecisionPr
import dev.herdertower.phone.api.DecisionSends
import dev.herdertower.phone.api.DecisionsApi
import dev.herdertower.phone.api.Question
import dev.herdertower.phone.api.QuestionOption
import dev.herdertower.phone.api.QuestionTab
import dev.herdertower.phone.api.Recommendation
import dev.herdertower.phone.api.Scores
import dev.herdertower.phone.api.TabRecommendations
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** An open card keeps its height and its answers' places: whatever comes late waits until it is asked for, and a press on what doesn't hold any more sends nothing. */
class SteadyModelTest {
    private val card = Decision(id = "a", kind = "question", title = "Which green?", options = listOf(DecisionOption("Green 1", pick = true), DecisionOption("Green 2")))

    @Test fun wordsThatComeLateWait() {
        val now = card.copy(summary = "Two are readable on wood.", titleFull = "Which green for the shelf labels?", options = listOf(DecisionOption("Green 1", "It is what the others have", true), DecisionOption("Green 2", "Later")))
        assertFalse(SteadyModel.asksAnew(card, now))
        assertEquals("nothing on it changes", card, SteadyModel.keep(card, now))
        assertEquals("and its answers are the same ones", SteadyModel.asks(card, emptyMap(), null), SteadyModel.asks(SteadyModel.keep(card, now), emptyMap(), null))
    }

    /** A long question gets a short headline a few seconds after it came up: not under the user's finger. */
    @Test fun aShorterHeadlineWaitsToo() {
        val asked = "May I open the release PR from dev into main now, carrying the switch and two more changes?"
        val long = card.copy(title = "May I open the release PR from dev into main now, carrying…", titleFull = asked)
        val now = long.copy(title = "Open the release PR now?", asked = asked, summary = "As asked: $asked\nIt carries one switch.")
        assertFalse(SteadyModel.asksAnew(long, now))
        assertEquals(long, SteadyModel.keep(long, now))
        assertEquals("its headline is what it was", asked, DecisionModel.headline(SteadyModel.keep(long, now)))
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

    private val stillFor = STILL_MS + 1

    private fun words(seen: Decision, now: Decision, answer: String = "Green 1") {
        val c = open(seen, now)
        assertEquals(SteadyModel.News.Words, c.news)
        assertTrue(c.takes(answer))
        assertTrue("an answer within its Undo goes in", DecisionsApi.sameQuestion(seen, now))
    }

    /** A command gets a line of its own, and its title goes before the command (the tower's `view`). */
    @Test fun aCommandWithALineOfItsOwnIsStillTheSame() {
        val seen = card.copy(kind = "permission", title = "Allow: Sort the shelf labels", titleFull = "Allow: Sort the shelf labels", asked = "", detail = "$ sort labels.txt", summary = "")
        val now = seen.copy(title = "Sorts the labels by name", detail = "Allow: Sort the shelf labels\n\n$ sort labels.txt", summary = "It changes no file.")
        words(seen, now)
        assertEquals("another command under the same title", SteadyModel.News.Changed, open(seen, now.copy(detail = "Allow: Sort the shelf labels\n\n$ rm labels.txt")).news)
        assertEquals("nor one that only starts like it", SteadyModel.News.Changed, open(seen, now.copy(detail = "Allow: Sort the shelf labels\n\n$ sort labels.txt && rm labels.txt")).news)
    }

    /** More than 110 characters: the tower cuts it, and what it cut off goes before the text. */
    @Test fun aLongQuestionIsStillTheSame() {
        val whole = "Should the summer prices go on the shelf labels tonight, or do we wait until the new card reader has been tried in both shops for a week?"
        val cut = "Should the summer prices go on the shelf labels tonight, or do we wait until the new card reader has been…"
        val seen = card.copy(title = cut, titleFull = whole, asked = "", detail = "…tried in both shops for a week?\n\nBoth are ready.", summary = "")
        val now = seen.copy(title = "Summer prices tonight, or after the card reader's week?", detail = "$whole\n\nBoth are ready.", summary = "Both are ready.")
        words(seen, now)
        words(seen.copy(detail = "…tried in both shops for a week?"), now.copy(detail = whole))
        assertEquals("another text", SteadyModel.News.Changed, open(seen, now.copy(detail = "$whole\n\nOnly one is ready.")).news)
        // Cut after a sentence of its own there is no "…"; a colon there is left out.
        for ((head, rest) in listOf("The summer prices are ready for both shops." to "Should they go on the shelf labels tonight, or do we wait until the new card reader has been tried?",
            "These are the summer prices for both of the shops" to "should they go on the shelf labels tonight, or do we wait until the new card reader has been tried?")) {
            val all = if (head.endsWith(".")) "$head $rest" else "$head: $rest"
            val first = seen.copy(title = head, titleFull = all, detail = "$rest\n\nBoth are ready.")
            words(first, first.copy(title = "Summer prices tonight?", detail = "$all\n\nBoth are ready."))
        }
    }

    /** The text begins with the question itself: only what the tower put before it is left out. */
    @Test fun aTextThatBeginsWithTheQuestionIsStillTheSame() {
        val seen = card.copy(title = "Which green?", titleFull = "Which green?", asked = "", detail = "Which green?\n\nThe shelf is by the window.", summary = "")
        words(seen, seen.copy(title = "The shelf's green", asked = "Which green?", detail = "Which green?\n\nWhich green?\n\nThe shelf is by the window."))
    }

    /** What a tower sends when its words for a question come (herdr-tower #50): another title, and the question before the rest of the text. */
    @Test fun aQuestionInTheTowersWordsIsStillTheSame() {
        val asks = "Should I build (d) and (c), or only (b)?"
        val said = "I looked at the list. (b) is calmer, (c) puts the prices first, (d) is the gift note. $asks"
        val was = card.copy(title = asks, titleFull = asks, asked = "", detail = said, summary = "I looked at the list.")
        val now = was.copy(title = "Gift note and prices first, or only the calmer list?", asked = asks, detail = "$asks\n\n$said", full = said, summary = "As asked: $asks\nAll are tested.")
        val c = open(was, now)
        assertEquals(SteadyModel.News.Words, c.news)
        assertTrue(c.takes("Green 1"))
        assertEquals(asks, c.shown.title)
        assertTrue("an answer given just before they came goes in", DecisionsApi.sameQuestion(was, now))
        assertFalse("another text is another question", DecisionsApi.sameQuestion(was, now.copy(detail = "$asks\n\nI looked at the other list.")))
        val run = card.copy(kind = "permission", title = "sudo", titleFull = "sudo", detail = "rm shelf")
        assertFalse("a command, to the letter", DecisionsApi.sameQuestion(run, run.copy(detail = "sudo rm shelf")))
    }

    /** [now] on a card that has stood there with [shown] for a while. */
    private fun open(shown: Decision, now: Decision, set: Question? = null, setNow: Question? = set): Steady =
        Keeping().run { look(shown, set, true, 0); look(now, setNow, true, stillFor) }

    /** The tower gives "Go ahead / Not yet" first and its own answers some seconds later: 22 December, "Only the calmer list" came up where "Go ahead" was. */
    @Test fun otherAnswersNeverComeUnderTheFinger() {
        val first = Decision(id = "q", kind = "question", title = "Should I build (d) and (c), or only (b)?", options = listOf(DecisionOption("Go ahead", pick = true), DecisionOption("Not yet")))
        val own = first.copy(options = listOf(DecisionOption("Build both", "both are tested", true), DecisionOption("Only the calmer list"), DecisionOption("Not yet")))
        val card = open(first, own)
        assertEquals("it shows what it showed", first, card.shown)
        assertEquals(SteadyModel.News.Answers, card.news)
        assertFalse("nothing to read in the details for it", card.words)
        assertFalse("no answer any more: nothing is sent", card.takes("Go ahead"))
        assertTrue("one that still is", card.takes("Not yet"))
        assertEquals("sent as the answer it is now", 2, DecisionsApi.placeOf(own, "Not yet", 1))
        assertEquals("New answers ▾", SteadyModel.word(card.news, card.answer, short = false))
    }

    /** The card with their question on it is open when the tower gives up handing it on. */
    @Test fun thatNobodyGotTheirQuestionIsSaidOnTheOpenCard() {
        val asked = AskedBack(1, "is it tested?", 10)
        val waits = card.copy(askedBack = listOf(asked), again = DecisionBack("Waiting for the answer to it, asked", 10))
        val marked = open(waits, waits.copy(askedBack = listOf(asked.copy(unreached = "no tower")), again = DecisionBack("Your question reached nobody", 10)))
        assertEquals("the card stays as it is", waits, marked.shown)
        assertTrue("and says it", marked.nobody)
        assertFalse(marked.answer)
        assertTrue("its answers are the same ones", marked.takes(card.options.first().label))
        // As the towers say it that mark the question: the line has a time of its own, and the reason.
        val own = open(waits, waits.copy(askedBack = listOf(asked.copy(unreached = "The tower isn't running.")), again = DecisionBack("Your question \"is it tested?\" reached nobody (The tower isn't running). Asked", 40)))
        assertEquals("the card stays as it is", waits, own.shown)
        assertTrue("and says it", own.nobody)
        assertTrue(own.takes(card.options.first().label))
        // A tower that says it by the time only: the card shows it at once, as before.
        val timed = waits.copy(again = DecisionBack("Your question reached nobody", 40))
        assertEquals(timed, open(waits, timed).shown)
        assertFalse(open(waits, timed).nobody)
        // An answer to another question of theirs is the better news.
        val both = open(waits, waits.copy(askedBack = listOf(asked.copy(answer = "Yes.", answeredMs = 20), AskedBack(2, "who made it?", 15, unreached = "no tower")), again = DecisionBack("both", 20)))
        assertTrue(both.answer)
        assertFalse(both.nobody)
    }

    @Test fun whatIsNewShowsWhenItIsAskedFor() {
        val now = card.copy(options = listOf(DecisionOption("Blue", pick = true)))
        val k = Keeping()
        k.look(card, null, true, 0)
        val waits = k.look(now, null, true, stillFor)
        assertEquals(card, waits.shown)
        waits.showAll()
        assertEquals(now, k.look(now, null, true, stillFor + 1).shown)
        val later = now.copy(options = card.options)
        assertEquals("and from then on that stays", now, k.look(later, null, true, 3 * stillFor).shown)
    }

    /** While its answers take no press anyway, everything goes in; and nobody has read a card yet they only come back to. */
    @Test fun whatNobodyHasReadYetIsAlwaysTheNewest() {
        val now = card.copy(options = listOf(DecisionOption("Blue", pick = true)))
        val k = Keeping()
        k.look(card, null, true, 0)
        assertEquals("the first moment", now, k.look(now, null, true, STILL_MS - 1).shown)
        assertEquals(now, k.look(card, null, true, 5_000).shown)
        k.front()
        assertEquals("no connection yet: whatever there is", card, k.look(card, null, false, 9_000).shown)
        assertEquals("the queue as it is now", now, k.look(now, null, true, 12_000).shown)
        assertEquals("a lost connection alone changes nothing", now, k.look(card, null, false, 20_000).shown)
        assertEquals(now, k.look(card, null, true, 25_000).shown)
    }

    @Test fun aCardThatAsksSomethingElseSendsNothing() {
        val run = card.copy(kind = "permission", detail = "ls shelf")
        for ((was, other) in listOf(card to card.copy(title = "Which blue?"), card to card.copy(kind = "permission"), run to run.copy(detail = "rm -r shelf"))) {
            val c = open(was, other)
            assertEquals("the card stays as it is", Triple(was.title, was.detail, was.options), Triple(c.shown.title, c.shown.detail, c.shown.options))
            assertEquals(SteadyModel.News.Changed, c.news)
            assertFalse("the same words, for another question", c.takes("Green 1"))
            assertFalse(c.takes(null))
        }
        assertTrue("asked again after it was over: shown at once", SteadyModel.asksAnew(card, card.copy(again = DecisionBack(atMs = 5))))
        assertTrue("another card", SteadyModel.asksAnew(card, card.copy(id = "b")))
    }

    /** Asked by two sessions, the first leaves, the second has the same answers in another order, with another pick. */
    @Test fun aPressGoesByItsWordsWhateverPlaceTheyHaveNow() {
        val now = card.copy(options = listOf(DecisionOption("Green 2", pick = true), DecisionOption("Green 1")))
        val c = open(card, now)
        assertEquals(card, c.shown)
        assertTrue(c.takes("Green 1"))
        assertEquals(1, DecisionsApi.placeOf(now, "Green 1", 0))
    }

    /** What an answer was called first counts only at its own place, and never when it could be another one. */
    @Test fun anAnswerWithANewNameIsStillTheSame() {
        val codes = card.copy(options = listOf(DecisionOption("(b)", pick = true), DecisionOption("(c)")))
        val named = card.copy(options = listOf(DecisionOption("The calmer list", pick = true, was = "(b)"), DecisionOption("Prices first", was = "(c)")))
        val c = open(codes, named)
        assertEquals(codes.options, c.shown.options)
        assertTrue(c.takes("(b)"))
        assertEquals(1, DecisionsApi.placeOf(named, "(c)", 1))
        assertNull("another place", DecisionsApi.placeOf(named, "(c)", 0))
        assertNull("two could be meant", DecisionsApi.placeOf(named.copy(options = named.options + DecisionOption("(b)")), "(b)", 0))
        assertEquals("the same words twice: its own place", 1, DecisionsApi.placeOf(card.copy(options = listOf(DecisionOption("Yes"), DecisionOption("Yes"))), "Yes", 1))
    }

    /** The words of an answer stay and what they send becomes another text: that is another answer, and a press meant for the first sends nothing. */
    @Test fun anotherTextBehindTheSameWordsIsAnotherAnswer() {
        fun sends(first: String, note: String = "") = card.copy(sends = listOf(DecisionSends(choice = 0, label = "Green 1", text = first, note = note)))
        val read = sends("Green 1, on the doors too.")
        val c = open(read, sends("Green 1, on the shelves only."))
        assertEquals(SteadyModel.News.Answers, c.news)
        assertEquals("it goes on showing what was read", read.sends, c.shown.sends)
        assertFalse(c.takes("Green 1"))
        assertTrue("nothing else is behind this one", c.takes("Green 2"))
        assertFalse("only another text: nothing to read in the details", c.words)
        // It moved, with its text.
        val moved = open(read, read.copy(options = read.options.reversed(), sends = read.sends!!.map { it.copy(choice = 1) }))
        assertTrue(moved.takes("Green 1"))
        assertTrue("the tower's note alone changes no answer", open(read, sends("Green 1, on the doors too.", "It also tells the kitchen.")).takes("Green 1"))
        // From a tower that doesn't tell to one that does.
        assertFalse(open(card, read).takes("Green 1"))
        assertEquals(SteadyModel.News.None, open(card.copy(sends = emptyList()), card.copy(sends = emptyList())).news)
    }

    /**
     * Only its question set is another one, asking the same with the same answers: what was read is what it asks now, so the press
     * names that set. With the old one the tower would refuse it, each time, and there would be nothing new to look at.
     */
    @Test fun aPressNamesTheSetThatAsksTheSameNow() {
        val c = open(card.copy(questionId = "q1"), card.copy(questionId = "q2"))
        assertEquals(SteadyModel.News.None, c.news)
        assertEquals("q2", DecisionsApi.said(c.shown, 0).question)
        assertTrue(c.takes("Green 1"))
    }

    @Test fun aRiskIsNeverHeldBack() {
        val c = open(card, card.copy(scores = Scores(risk = "high"), options = listOf(DecisionOption("Blue"))))
        assertEquals("high", c.shown.scores?.risk)
        assertEquals("its answers still are where they were", card.options, c.shown.options)
        assertNotEquals("and rest a moment", SteadyModel.asks(card, emptyMap(), null), SteadyModel.asks(c.shown, emptyMap(), null))
    }

    /** "Merge into dev" must not become a merge of two. */
    @Test fun aMergeKeepsThePullRequestsItShowed() {
        val one = DecisionPr(repo = "o/shop", number = 1, checks = "pass")
        val two = DecisionPr(repo = "o/shop", number = 2, checks = "pass")
        val merge = Decision(id = "m", kind = "merge", title = "Merge #1", prs = listOf(one), options = listOf(DecisionOption("Merge #1")))
        val joined = open(merge, merge.copy(title = "Merge #1 and #2", prs = listOf(two, one.copy(checks = "pending")), options = listOf(DecisionOption("Merge #2"), DecisionOption("Merge #1"))))
        assertEquals(SteadyModel.News.Words, joined.news)
        assertEquals(listOf(1L to "pending"), joined.shown.prs.map { it.number to it.checks })
        assertEquals(merge.options, joined.shown.options)
        assertTrue("the one it showed can be merged", joined.takes(null))
        assertFalse("one that left the card can't", open(merge.copy(prs = listOf(one, two)), merge).takes(null))
    }

    /** A card whose answers are its session's dialog. */
    @Test fun aDialogsAnswersStayToo() {
        fun set(id: String, vararg o: String) = Question(id = id, session = "t1", tabs = listOf(QuestionTab(question = "Which one?", options = o.map { QuestionOption(it) })))
        val d = Decision(id = "b", kind = "blocked", title = "Blocked")
        val read = open(d, d, null, set("s", "Yes", "No"))
        assertNull("read since: it waits", read.set)
        assertEquals(SteadyModel.News.Answers, read.news)
        val other = open(d, d, set("s", "Yes", "No"), set("s", "No", "Never"))
        assertEquals("Yes", other.set?.tabs?.single()?.options?.first()?.label)
        assertFalse(other.takes("Yes"))
        assertTrue(other.takes("No"))
        assertFalse("another dialog", open(d, d, set("s", "Yes"), set("t", "Yes")).takes("Yes"))
        assertFalse("none any more", open(d, d, set("s", "Yes"), null).takes("Yes"))
    }

    /** The dialog's answers keep their names, and one of them types something else by now: nobody read that, and no tower compares it for a set. */
    @Test fun anotherTextBehindADialogsAnswerIsAnotherAnswer() {
        fun set(text: String) = Question(
            id = "s", session = "t1", tabs = listOf(QuestionTab(question = "Open it?", options = listOf(QuestionOption("Yes"), QuestionOption("No")))),
            recommendations = listOf(TabRecommendations(0, listOf(Recommendation("Open it", "", buildJsonObject { put("other", text) }), Recommendation("No", "", JsonPrimitive(1))))),
        )
        val d = Decision(id = "b", kind = "blocked", title = "Blocked")
        val c = open(d, d, set("Open it to guests."), set("Open it to guests, and delete the old page."))
        assertEquals(SteadyModel.News.Answers, c.news)
        assertFalse(c.takes("Open it"))
        assertTrue(c.takes("No"))
        assertEquals("it goes on showing what was read", listOf("Open it to guests."), DecisionsApi.sentWith(c.set!!, "Open it"))
        assertTrue("the same text", open(d, d, set("Open it to guests."), set("Open it to guests.")).takes("Open it"))
    }

    /** "Resolve conflicts" with another text by now: the press says that, as one on an answer does, and the merge itself still goes. */
    @Test fun aPrsOwnButtonSendsOnlyWhatWasRead() {
        val pr = DecisionPr(repo = "o/shop", number = 1, checks = "pass")
        fun merge(text: String?) = Decision(id = "m", kind = "merge", title = "Merge #1", prs = listOf(pr), options = listOf(DecisionOption("Merge #1")), sends = listOfNotNull(text?.let { DecisionSends(question = "o/shop#1", label = "Resolve conflicts", text = it) }))
        val c = open(merge("Merge dev in."), merge("Merge dev in, and push."))
        assertEquals(SteadyModel.News.Words, c.news)
        assertFalse(c.takesFor("o/shop#1"))
        assertTrue(c.takes(null))
        assertEquals(SteadyModel.CHANGED, SteadyModel.notSent(c.news))
        assertFalse("nothing was said of it", open(merge(null), merge("Merge dev in.")).takesFor("o/shop#1"))
        assertTrue(open(merge("Merge dev in."), merge("Merge dev in.").copy(title = "Merge #1 now")).takesFor("o/shop#1"))
        assertTrue("its tower doesn't tell", open(merge(null).copy(sends = null), merge(null).copy(sends = null)).takesFor("o/shop#1"))
    }

    @Test fun theAnswerToTheUsersQuestionWaitsUntilItIsAskedFor() {
        val waits = card.copy(askedBack = listOf(AskedBack(1, "is it tested?", 10)), again = DecisionBack("Waiting for the answer to it, asked", 10))
        val told = waits.copy(askedBack = listOf(AskedBack(1, "is it tested?", 10, "Yes.", "the tower", 20)), again = DecisionBack("You asked it: Yes.", 20))
        assertFalse("nothing moves", SteadyModel.asksAnew(waits, told))
        assertEquals(waits, SteadyModel.keep(waits, told))
        assertTrue(SteadyModel.answered(waits, told))
        assertFalse(SteadyModel.answered(told, told))
        assertEquals("a press on what it shows still counts, as on the Mac", SteadyModel.asks(waits, emptyMap(), null), SteadyModel.asks(SteadyModel.keep(waits, told), emptyMap(), null))
        assertNotEquals("shown, the answers rest a moment", SteadyModel.asks(waits, emptyMap(), null), SteadyModel.asks(told, emptyMap(), null))
    }

    /** The same question in the tower's own words can be answered; another one under the same id, with the same two answers, never. */
    @Test fun anotherQuestionWithTheSameAnswersTakesNone() {
        val codes = card.copy(title = "S2-04 as (b)?", titleFull = "S2-04 as (b)?", asked = "")
        assertEquals("the same in other words", SteadyModel.News.Words, SteadyModel.news(codes, codes.copy(title = "Who gets the gift note?", titleFull = "Who gets the gift note?", asked = "S2-04 as (b)?", summary = "As asked: S2-04 as (b)?")))
        assertEquals("another", SteadyModel.News.Changed, SteadyModel.news(codes, codes.copy(title = "S2-05 as (b)?", titleFull = "S2-05 as (b)?")))
        assertEquals("another, worded anew already", SteadyModel.News.Changed, SteadyModel.news(codes, codes.copy(title = "Who pays?", titleFull = "Who pays?", asked = "S2-05 as (b)?")))
    }
}
