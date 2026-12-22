package dev.herdertower.phone.ui

import dev.herdertower.phone.api.Choice
import dev.herdertower.phone.api.Question
import dev.herdertower.phone.api.QuestionOption
import dev.herdertower.phone.api.QuestionTab
import dev.herdertower.phone.api.Recommendation
import dev.herdertower.phone.api.TabRecommendations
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
        p.sending = true
        p.look(emptyList())
        assertEquals("nobody knows yet", SetPage.End.Open, p.end())
        p.mine = true
        p.sending = false
        assertEquals(SetPage.End.Done, p.end())
        p.look(listOf(half))
        assertEquals("its words were a question: the card says so", SetPage.End.Done, p.end())
        p.look(emptyList())
        p.mine = false
        assertEquals("it was refused", SetPage.End.Lost, p.end())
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
}
