package dev.herdertower.phone.ui

import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionOption
import dev.herdertower.phone.api.DecisionPr
import dev.herdertower.phone.api.DecisionSends
import dev.herdertower.phone.api.Pr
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
import org.junit.Test

/** What an answer sends beyond its words is on the card before it is pressed. */
class SendsModelTest {
    private val d = Decision(id = "a", kind = "raised", title = "Put the summer menu online?", options = listOf(DecisionOption("Not yet"), DecisionOption("Yes", pick = true)))
    private fun sends(text: String, note: String = "", choice: Int = 1) = DecisionSends(choice = choice, label = d.options[choice].label, text = text, note = note)

    @Test fun aShortTextStandsInItsButtonWhole() {
        val c = d.copy(sends = listOf(sends(" Put it online, and open it to guests as well. ")))
        assertEquals("Sends \u201cPut it online, and open it to guests as well.\u201d", SendsModel.line(c, 1))
        assertNull("this one sends its words", SendsModel.line(c, 0))
        assertEquals("nothing more to read", emptyList<DecisionSends>(), SendsModel.toRead(c))
        for (older in listOf(d, d.copy(sends = emptyList()))) {
            assertNull(SendsModel.line(older, 1))
            assertEquals(emptyList<DecisionSends>(), SendsModel.toRead(older))
        }
    }

    /** Never the first words of it alone: what is cut off can be the "and delete the old page". */
    @Test fun aLongOneSaysSoAndIsReadWhole() {
        val long = sends("Put it online. " + "One more dish. ".repeat(20) + "Then delete the old page.")
        for (e in listOf(long, sends("Yes.\nAnd tell the kitchen."), sends("Yes, please.", note = "It also ends its reviewer."))) {
            val c = d.copy(sends = listOf(e))
            assertEquals(SendsModel.MORE, SendsModel.line(c, 1))
            assertEquals(listOf(e), SendsModel.toRead(c))
            assertEquals("Read what \u201cYes\u201d sends\u2026", SendsModel.open(SendsModel.toRead(c)))
        }
        val both = d.copy(sends = listOf(sends("No.\nWait for Monday.", choice = 0), long))
        assertEquals("as the buttons stand: the pick first", listOf("Yes", "Not yet"), SendsModel.toRead(both).map { it.label })
        assertEquals("Read what the answers send\u2026", SendsModel.open(SendsModel.toRead(both)))
        assertEquals("Read what the answers send\u2026", SendsModel.open(listOf(long.copy(label = "Yes, and all that comes with it"))))
    }

    /** One press answers several questions: what it sends to each is read together, by its question. */
    @Test fun oneAnswerForSeveralQuestions() {
        val c = d.copy(sends = listOf(sends("Blue.").copy(question = "Which colour?", tab = 1, label = "Blue"), sends("Yes, open it.").copy(question = "Open it?", tab = 0)))
        assertEquals(SendsModel.MORE, SendsModel.line(c, 1))
        assertEquals(listOf("Open it?", "Which colour?"), SendsModel.toRead(c).map(SendsModel::question))
    }

    /** What a button does besides sending its text is told on the page, so the button says that there is more. */
    @Test fun aNoteIsReadToo() {
        val c = d.copy(options = listOf(DecisionOption("Not yet"), DecisionOption("Close it", pick = true)), sends = listOf(sends("tower space close \"pier house\"", note = "The tower does this itself.").copy(label = "Close it")))
        assertEquals(SendsModel.MORE, SendsModel.line(c, 1))
        assertEquals("Read what \u201cClose it\u201d sends\u2026", SendsModel.open(SendsModel.toRead(c)))
        assertEquals(1, SendsModel.toRead(c).size)
    }

    /** A blocked card is answered with its session's dialog: what those answers type is on it too. */
    @Test fun aBlockedCardSaysItOfItsSessionsDialog() {
        fun set(text: String) = Question(
            id = "q1", session = "t5", tabs = listOf(QuestionTab(question = "Open it?", options = listOf(QuestionOption("Yes"), QuestionOption("No")))),
            recommendations = listOf(TabRecommendations(0, listOf(Recommendation("Open it", "", buildJsonObject { put("other", text) }), Recommendation("No", "", JsonPrimitive(1))))),
        )
        val blocked = Decision(id = "b", kind = "blocked", title = "Blocked")
        val short = set("Yes, and delete the old page.")
        assertEquals("Sends \u201cYes, and delete the old page.\u201d", SendsModel.line(DecisionModel.blockedCard(short), 0))
        assertNull(SendsModel.line(DecisionModel.blockedCard(short), 1))
        assertEquals(emptyList<DecisionSends>(), SendsModel.toRead(blocked, set = short))
        val long = set("Yes.\nThen delete the old page.")
        assertEquals(SendsModel.MORE, SendsModel.line(DecisionModel.blockedCard(long), 0))
        assertEquals("Read what \u201cOpen it\u201d sends\u2026", SendsModel.open(SendsModel.toRead(blocked, set = long)))
        assertEquals("Yes.\nThen delete the old page.", SendsModel.toRead(blocked, set = long).single().text)
    }

    /** A merge card has them by PR, and says those whose button is there. */
    @Test fun aPrsOwnButtonIsReadToo() {
        val stuck = Pr(repo = "o/app", number = 12, state = "open", mergeable = "conflicting", mergeState = "dirty", base = "dev")
        val e = DecisionSends(question = "o/app#12", label = "Resolve conflicts", text = "Merge dev in.\nPush.")
        val m = Decision(id = "m", kind = "merge", prs = listOf(DecisionPr("o/app", 12, "dev", "pass"), DecisionPr("o/app", 13, "dev", "pass")), options = listOf(DecisionOption("#12"), DecisionOption("#13")), sends = listOf(e))
        val known = mapOf("o/app#12" to stuck)
        assertEquals(setOf("o/app#12"), SendsModel.offered(m, known, true, emptyMap()))
        assertEquals(listOf(e), SendsModel.toRead(m, SendsModel.offered(m, known, true, emptyMap())))
        assertEquals("no button, nothing to read", emptyList<DecisionSends>(), SendsModel.toRead(m, SendsModel.offered(m, known, false, emptyMap())))
        assertEquals("\u201cResolve conflicts\u201d on #12", SendsModel.head(e))
        assertNull(SendsModel.question(e))
        assertNull("a PR's isn't an answer's", SendsModel.line(m, 0))
    }
}
