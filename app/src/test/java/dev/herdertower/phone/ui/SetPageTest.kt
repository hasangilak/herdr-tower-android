package dev.herdertower.phone.ui

import dev.herdertower.phone.api.Choice
import dev.herdertower.phone.api.Question
import dev.herdertower.phone.api.QuestionOption
import dev.herdertower.phone.api.QuestionTab
import dev.herdertower.phone.api.Recommendation
import dev.herdertower.phone.api.FilePart
import dev.herdertower.phone.api.TabRecommendations
import dev.herdertower.phone.data.Fate
import dev.herdertower.phone.data.SetNote
import dev.herdertower.phone.data.TowerSession
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetPageTest {
    private fun tab(title: String, question: String, vararg options: String, multi: Boolean = false) =
        QuestionTab(title, question, options.map { QuestionOption(it) }, multi, allowsOther = true)

    private val beds = tab("Beds", "Which bed gets the beans?", "The long one", "The round one")
    private val paths = tab("Paths", "What goes on the paths?", "Bark", "Gravel")
    private val unread = tab("Paths", "")
    /** As the tower read it first: its second question isn't known yet. */
    private val half = Question(id = "q1", session = "t1", kind = "claude-ask", title = "2 questions: Beds, Paths", tabs = listOf(beds, unread))
    private val whole = half.copy(id = "q2", tabs = listOf(beds, paths), replaces = "q1")

    private fun page(vararg open: Question) = SetPage(open.first().id).apply { look(open.toList()) }
    private fun typed(words: String) = TabDraft(other = words, touched = true)

    @Test fun aSetReadAgainKeepsWhatFitsAndTheWords() {
        val p = page(half)
        p.set(0, TabDraft(setOf(1), touched = true))
        p.set(1, typed("Bark, but only by the shed"))
        // The new one comes before the old one goes.
        p.look(listOf(half, whole))
        assertEquals("q2", p.id)
        p.look(listOf(whole))
        assertEquals(SetPage.End.Open, p.end())
        assertEquals("the same question", setOf(1), p.drafts[0]!!.picks)
        assertEquals("Bark, but only by the shed", p.drafts[1]!!.other)
        assertEquals(setOf(1), p.changed)
        assertEquals("they count once it was read", setOf(1), p.unread)
        p.read(1)
        assertTrue(p.unread.isEmpty())
        assertEquals("the notice stays", setOf(1), p.changed)
    }

    @Test fun anOptionsPlaceMeansNothingUnderAnotherQuestion() {
        val p = page(whole.copy(replaces = null))
        p.set(1, TabDraft(setOf(0), touched = true))
        p.look(listOf(whole.copy(id = "q3", replaces = "q2", tabs = listOf(beds, tab("Paths", "What goes on the paths?", "Gravel", "Bark")))))
        assertTrue(p.drafts[1]!!.picks.isEmpty())
        assertEquals(setOf(1), p.unread)
        // One nobody touched is simply the new question's.
        val q = page(half)
        q.look(listOf(whole))
        assertTrue(q.unread.isEmpty() && q.changed.isEmpty())
    }

    @Test fun overWithoutTheirWordsThePageKeepsThem() {
        val p = page(half)
        p.set(0, typed("The one by the wall"))
        p.look(emptyList())
        assertEquals(SetPage.End.Lost, p.end())
        assertEquals(listOf("Which bed gets the beans?" to "The one by the wall"), p.words())
        val answered = page(half)
        answered.set(0, typed("The one by the wall"))
        answered.look(listOf(half.copy(status = "answered")))
        assertEquals("answered on the Mac", SetPage.End.Lost, answered.end())
    }

    @Test fun nothingOfTheirsLeftBehindItIsDone() {
        val p = page(half)
        p.set(0, TabDraft(setOf(0), touched = true))
        p.look(emptyList())
        assertEquals(SetPage.End.Done, p.end())
    }

    @Test fun theirOwnAnswerIsDoneOnceItIsIn() {
        val p = page(half)
        p.set(0, typed("The one by the wall"))
        for (on in listOf(Fate.Sending, Fate.Asking)) {
            p.look(emptyList(), on)
            assertEquals("nobody knows yet", SetPage.End.Open, p.end())
            assertTrue(p.busy)
        }
        for (not in listOf(Fate.Refused, Fate.Unknown)) {
            p.look(emptyList(), not)
            assertEquals("the words stay", SetPage.End.Lost, p.end())
        }
        p.look(emptyList(), Fate.In)
        assertEquals(SetPage.End.Done, p.end())
        p.look(listOf(half), Fate.Begun)
        assertEquals("its words were a question: the card says so", SetPage.End.Done, p.end())
    }

    /** Turned, or left and opened again, while the answer is on its way: the new page has the words, and still knows. */
    @Test fun aPageMadeAnewKnowsThatItsAnswerWentIn() {
        val p = page(half)
        p.set(0, typed("The one by the wall"))
        val on = half.copy(status = "answering")
        val turned = SetPage("q1", p.keep()).apply { look(listOf(on), Fate.Sending) }
        assertEquals("The one by the wall", turned.drafts[0]!!.other)
        assertTrue(turned.busy)
        turned.look(listOf(half.copy(status = "answered")), Fate.In)
        assertEquals("not: it wasn't sent", SetPage.End.Done, turned.end())
        turned.look(emptyList(), Fate.In)
        assertEquals(SetPage.End.Done, turned.end())
    }

    /** Over, and asked once more while the page still stands there. */
    @Test fun askedAgainWhatStandsThereIsReadFirst() {
        val p = page(whole.copy(replaces = null))
        p.set(0, TabDraft(setOf(1), touched = true))
        p.set(1, typed("Bark"))
        p.look(emptyList())
        p.look(listOf(whole.copy(replaces = null)))
        assertTrue(p.drafts[0]!!.picks.isEmpty())
        assertEquals("Bark", p.drafts[1]!!.other)
        assertEquals(setOf(0, 1), p.unread)
        assertEquals("the same, once more", setOf(0, 1), p.again)
        p.read(1)
        assertEquals("the notice stays", setOf(0, 1), p.again)
        // Another question isn't "asked again".
        val q = page(half)
        q.set(1, typed("Bark"))
        q.look(listOf(whole))
        assertEquals(setOf(1), q.unread)
        assertTrue(q.again.isEmpty())
    }

    /** The set changed between, twice, or the phone was turned: a pick is gone with the first change, and the question is still not read. */
    @Test fun aChangeUnderAPickStaysToBeRead() {
        val p = page(whole.copy(replaces = null))
        p.set(1, TabDraft(setOf(0), touched = true))
        val other = whole.copy(id = "q3", replaces = "q2", tabs = listOf(beds, tab("Paths", "Who does the paths?", "Me", "The neighbours")))
        p.look(listOf(other))
        assertEquals(setOf(1), p.unread)
        val turned = SetPage("q3", p.keep()).apply { look(listOf(other)) }
        assertEquals("turned", setOf(1), turned.unread)
        val third = other.copy(id = "q4", replaces = "q3", tabs = listOf(beds, tab("Paths", "Who pays for the paths?", "Me", "The neighbours")))
        p.look(listOf(third))
        assertEquals("changed again", setOf(1), p.unread)
        assertEquals(setOf(1), p.changed)
    }

    /** The set went on under a third id, and the page never saw the second. */
    @Test fun thePageGoesOnAsWhatTheSetIsNow() {
        val p = page(half)
        p.set(0, typed("The one by the wall"))
        p.look(listOf(whole.copy(id = "q3", replaces = "q2")), now = "q3")
        assertEquals("q3", p.id)
        assertEquals("The one by the wall", p.drafts[0]!!.other)
        assertEquals(SetPage.End.Open, p.end())
    }

    @Test fun filesAreThereAgainToo() {
        val p = page(half)
        val plan = FilePart("plan.pdf", "application/pdf", ByteArray(1))
        p.set(0, TabDraft(files = listOf(plan), touched = true))
        assertEquals(listOf(plan), SetPage("q1", p.keep()).apply { look(listOf(half)) }.drafts[0]!!.files)
    }

    @Test fun oneOfTheTowersAnswersIsNotTheirWords() {
        val own = buildJsonObject { put("other", "Wait for the rain") }
        val p = page(half.copy(recommendations = listOf(TabRecommendations(0, listOf(Recommendation("Wait", "", own), Recommendation("Long", "", JsonPrimitive(0)))))))
        p.set(0, QuestionModel.draftOf(Choice.Own("Wait for the rain"), beds, touched = true))
        assertTrue(p.words().isEmpty())
        p.set(0, typed("Wait for the rain, then ask me"))
        assertEquals(1, p.words().size)
    }

    @Test fun leftAndOpenedAgainItIsAllThere() {
        val p = page(half)
        assertNull("nothing of theirs on it", p.keep())
        p.set(0, typed("The one by the wall"))
        val kept = p.keep()!!
        val again = SetPage("q1", kept).apply { look(listOf(half)) }
        assertEquals("The one by the wall", again.drafts[0]!!.other)
        assertTrue(again.unread.isEmpty())
        // Read again while the page was closed: under its new id, and only what fits counts.
        val p2 = page(half)
        p2.set(1, typed("Bark, but only by the shed"))
        val later = SetPage("q2", p2.keep()).apply { look(listOf(whole)) }
        assertEquals("Bark, but only by the shed", later.drafts[1]!!.other)
        assertEquals(setOf(1), later.unread)
    }

    @Test fun aTurnedPhoneDoesNotMakeAChangedQuestionReadOne() {
        val p = page(half)
        p.set(1, typed("Bark, but only by the shed"))
        p.look(listOf(whole))
        val turned = SetPage("q2", p.keep()).apply { look(listOf(whole)) }
        assertEquals("Bark, but only by the shed", turned.drafts[1]!!.other)
        assertEquals(setOf(1), turned.unread)
        turned.read(1)
        assertTrue("read once, also after the next turn", SetPage("q2", turned.keep()).apply { look(listOf(whole)) }.unread.isEmpty())
    }

    @Test fun wordsSaidForAnotherQuestionStayWordsToCheck() {
        val p = page(whole.copy(replaces = null))
        val asked = p.shown!!.tabs[1]
        p.look(listOf(whole.copy(id = "q3", replaces = "q2", tabs = listOf(beds, tab("Paths", "Who does the paths?", "Me", "The neighbours")))))
        p.heard(1, asked, TabDraft(setOf(0), touched = true), "the first one")
        assertEquals("the first one", p.drafts[1]!!.other)
        assertTrue(p.drafts[1]!!.picks.isEmpty())
        assertEquals(setOf(1), p.unread)
    }

    /** That nobody knows whether an answer is in: the tower's next list says only that the question is open. */
    @Test fun whatThePageSaysOfItsAnswer() {
        val q = Question(id = "q1", name = "beds", tabs = listOf(tab("", "Which bed?", "Long")))
        fun says(status: String, fate: Fate) = q.copy(status = status, error = TowerSession.UNSURE.takeIf { status == "failed" }).let { QuestionModel.statusWords(it, fate) to QuestionModel.failed(it, fate) }
        val unsure = "It isn't known yet whether your answer went in. If the question is still open in two minutes, it didn't: try again."
        assertEquals("the phone's own mark", unsure to true, says("failed", Fate.Unknown))
        assertEquals("the tower's list a second later", unsure to true, says("open", Fate.Unknown))
        assertEquals("it is at it", "Typing your answers into beds…" to false, says("answering", Fate.Unknown))
        assertEquals(null to false, says("open", Fate.Begun))
        assertEquals(false, says("failed", Fate.Asking).second)
        val refused = "Couldn't answer: it changed. Try again, or answer in the terminal."
        assertEquals(refused, QuestionModel.statusWords(q.copy(status = "failed", error = "it changed"), Fate.Refused))
        // The tower's next list has no reason any more.
        fun noted(status: String, fate: Fate, note: SetNote, error: String? = null) = q.copy(status = status, error = error).let { QuestionModel.statusWords(it, fate, note) to QuestionModel.failed(it, fate, note) }
        assertEquals(refused to true, noted("open", Fate.Refused, SetNote("it changed.")))
        assertEquals("its own whole sentence", "Not sent: the card had just changed." to true, noted("open", Fate.Refused, SetNote("Not sent: the card had just changed.")))
        assertEquals("the first try is in doubt, the second was refused", "$unsure The last try: beds is typing." to true, noted("open", Fate.Unknown, SetNote("beds is typing")))
        assertEquals("$unsure The last try: beds is typing." to true, noted("failed", Fate.Unknown, SetNote(), "beds is typing"))
        assertEquals("confirmed, and open all the same", "It is open again. Please look at it again." to true, noted("open", Fate.Unknown, SetNote(reopened = true)))
        assertEquals("Answered." to false, noted("answered", Fate.In, SetNote()))
    }
}
