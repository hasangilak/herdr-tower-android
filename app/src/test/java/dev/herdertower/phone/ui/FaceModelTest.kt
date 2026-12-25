package dev.herdertower.phone.ui

import dev.herdertower.phone.api.TakenBack
import dev.herdertower.phone.api.WaitingAnswer
import dev.herdertower.phone.api.DecisionBack
import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionOption
import dev.herdertower.phone.api.DecisionPr
import dev.herdertower.phone.api.DecisionSession
import dev.herdertower.phone.api.Scores
import dev.herdertower.phone.data.TowerSession
import dev.herdertower.phone.api.Pr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceModelTest {
    @Test fun aPrIsSaidByWhatItDoes() {
        val p = DecisionPr(repo = "o/shop", number = 318, base = "dev", title = "feat(checkout): a third delivery choice", body = "x", summary = "Shoppers can pick Express delivery. Two columns are added; nothing else changes.")
        assertEquals(FaceModel.Face("Shoppers can pick Express delivery", "Two columns are added; nothing else changes."), FaceModel.pr(p))
        assertEquals("#318 into dev", FaceModel.prLine(p))
        // Nobody described it: its title, without its ticket's code and its commit prefix.
        assertEquals("A third delivery choice", FaceModel.pr(p.copy(body = "", summary = "")).head)
    }

    @Test fun aTitleLosesItsCodesNotItsWords() {
        assertEquals("Add the help pages", FaceModel.plainTitle("ABC-911 feat(help-pages): add the help pages"))
        assertEquals("Add the help pages", FaceModel.plainTitle("feat!: ABC-911 add the help pages"))
        assertEquals("Add the help pages", FaceModel.plainTitle("[ABC-911] add the help pages"))
        assertEquals("Release notes for spring", FaceModel.plainTitle("Release notes for spring"))
        assertEquals("Support: count open gaps", FaceModel.plainTitle("Support: count open gaps"))
        // Nothing but a code: better than nothing.
        assertEquals("ABC-911", FaceModel.plainTitle("ABC-911"))
    }

    @Test fun theFirstSentenceEndsWhereANewOneBegins() {
        assertEquals("Version 2.5 is out" to "It is faster.", FaceModel.firstSentence("Version 2.5 is out. It is faster."))
        assertEquals("One sentence, e.g. this one" to "", FaceModel.firstSentence("One sentence, e.g. this one."))
        assertEquals("Does it work?" to "Yes.", FaceModel.firstSentence("Does it work? Yes."))
    }

    @Test fun severalPrsAreCounted() {
        val d = Decision(kind = "merge", title = "Merge PR #1 into dev, then PR #2 into dev (o/app)", prs = listOf(DecisionPr(number = 1), DecisionPr(number = 2)))
        assertEquals("2 pull requests to merge", FaceModel.face(d).head)
    }

    @Test fun aCommandNobodyExplainsIsShownItself() {
        val d = Decision(kind = "permission", title = "Allow a command", full = "rm -rf build/cache")
        assertEquals(FaceModel.Face("Allow a command", "rm -rf build/cache", code = true), FaceModel.face(d))
        val told = d.copy(summary = "It deletes the build's cache.")
        assertEquals("It deletes the build's cache.", FaceModel.face(told).summary)
        assertFalse(FaceModel.face(told).code)
    }

    @Test fun theLineIsPlaceAndTime() {
        val d = Decision(space = "library", firstMs = 0, waiting = 0)
        assertEquals("library", FaceModel.line(d, 1_000_000))
        assertEquals("library · 12 min", FaceModel.line(d.copy(firstMs = 1), 12 * 60_000 + 1))
        assertEquals("12 min", FaceModel.line(d.copy(firstMs = 1), 12 * 60_000 + 1, withSpace = false))
        assertFalse(FaceModel.line(d.copy(firstMs = 1), 60_001).contains("blocked"))
    }

    @Test fun whyAndRiskAreSentencesWithoutNumbers() {
        val d = Decision(kind = "question", why = "a choice", scores = Scores(risk = "high", riskWhy = "it reads production data", confidence = 0.9, brainConfidence = 0.9, decided = "escalate", decidedWhy = "high risk always comes to you"))
        assertEquals("It came to you because high risk always comes to you.", FaceModel.why(d))
        assertEquals("High risk: it reads production data.", FaceModel.risk(d))
        assertTrue(listOf(FaceModel.why(d), FaceModel.risk(d)).none { it!!.contains("0.9") })
        // The name of its kind is no reason.
        assertNull(FaceModel.why(d.copy(scores = null)))
        assertEquals("Needs your taste.", FaceModel.why(d.copy(scores = null, why = "needs your taste")))
    }

    @Test fun whoAsksInAList() {
        fun s(n: String) = DecisionSession(address = n, name = n)
        assertNull(FaceModel.who(Decision()))
        assertEquals("shop", FaceModel.who(Decision(sessions = listOf(s("shop")))))
        assertEquals("shop, docs and api", FaceModel.who(Decision(sessions = listOf(s("shop"), s("docs"), s("api")))))
    }

    @Test fun theTitleSaysTheCount() {
        assertEquals("Nothing needs you", FaceModel.title(0))
        assertEquals("1 needs you", FaceModel.title(1))
        assertEquals("12 need you", FaceModel.title(12))
    }

    @Test fun everyReasonIsKeptThePicksFirst() {
        val d = Decision(kind = "choice", options = listOf(DecisionOption("A"), DecisionOption("B", pick = true, why = "it reads at small sizes"), DecisionOption("C", why = "it is cheaper")))
        assertEquals(listOf("B" to "it reads at small sizes", "C" to "it is cheaper"), FaceModel.reasons(d))
    }

    @Test fun aReplyIsOneLineOfPlainWords() {
        assertEquals("Three things wait for you.", FaceModel.replyLine("**Three things wait for you.**\n\n- one\n- two"))
        assertEquals("Yes. The shelf plan is ready.", FaceModel.replyLine("Yes.\nThe shelf plan is ready."))
        assertEquals("the first of a list", FaceModel.replyLine("- the first of a list\n- the second"))
        assertEquals("Sent a picture", FaceModel.replyLine("  "))
    }

    @Test
    fun `a line with something to press stands before an older reply, not before a newer one`() {
        val a = TowerSession.AnsweredHere(Decision(id = "a", title = "Which green?"), "is it tested?", 1_000)
        val reply = ReplyModel.Exchange("status?", 400, "All quiet.", 500)
        fun line(went: DecisionModel.Went, waits: Boolean = false, news: Long? = null, over: String? = null) = AnswerLineModel.wantsAt(a.copy(over = over), went, waits, news)
        for (at in listOf(line(DecisionModel.Went.Reading), line(DecisionModel.Went.Asked), line(DecisionModel.Went.Failed), line(DecisionModel.Went.OnItsWay, waits = true))) {
            assertFalse("Undo and Open aren't hidden by what the tower said before", ReplyModel.first(reply, at))
            assertTrue("what it said since is shown", ReplyModel.first(reply.copy(at = 1_500), at))
        }
        assertFalse("the answer to one's question came after that", ReplyModel.first(reply.copy(at = 1_500), line(DecisionModel.Went.Asked, news = 2_000)))
        assertTrue("an answer that is in has nothing to press", ReplyModel.first(reply, line(DecisionModel.Went.In)))
        assertTrue(ReplyModel.first(reply, line(DecisionModel.Went.OnItsWay)))
        assertTrue("settled on another screen", ReplyModel.first(reply, line(DecisionModel.Went.In, waits = true, over = "Answered on your Mac: Green")))
    }

    @Test fun theAnswerLineNeverSaysAnsweredTooEarly() {
        val d = Decision(id = "d", kind = "choice", title = "Which colour?")
        val h = TowerSession.HeldAnswer(d, "Green\n and blue", 0, fromMs = 1_000, forMs = 4_000)
        assertEquals("Green and blue", AnswerLineModel.held(h))
        assertEquals("Sending: Green and blue", AnswerLineModel.held(h.copy(going = true)))
        assertEquals(1f, AnswerLineModel.left(h, 1_000), 0f)
        assertEquals(.5f, AnswerLineModel.left(h, 3_000), 0f)
        assertEquals(0f, AnswerLineModel.left(h, 9_000), 0f)
        val a = TowerSession.AnsweredHere(d, "Green", 9)
        assertEquals("Answered: Green", AnswerLineModel.done(a, DecisionModel.Went.In))
        assertEquals("On its way: Green", AnswerLineModel.done(a, DecisionModel.Went.OnItsWay))
        assertEquals("Not sent. It was dismissed already.", AnswerLineModel.done(a.copy(over = "It was dismissed already."), DecisionModel.Went.In))
    }

    @Test fun theQuestionAlwaysStaysAboveItsAnswers() {
        // Room for everything: the answers' share of the screen.
        assertEquals(504f, FaceModel.answersMost(card = 690f, room = 700f, asked = 90f, big = false), 0.1f)
        // 22 Dec: at 200% letters with Undo above it, the card showed two answers and no question.
        assertEquals(76f, FaceModel.answersMost(card = 200f, room = 420f, asked = 140f, big = true), 0.1f)
        // 22 Dec: Undo came and went above the card, and its answers moved under the finger by its height.
        assertEquals("with the line and without it", FaceModel.answersMost(card = 240f, room = 320f, asked = 130f, big = true, least = 240f), FaceModel.answersMost(card = 312f, room = 320f, asked = 130f, big = true, least = 240f), 0.1f)
        // A question higher than the card scrolls; the first answer is there all the same.
        assertEquals(76f, FaceModel.answersMost(card = 200f, room = 420f, asked = 400f, big = true), 0.1f)
        assertEquals(56f, FaceModel.answersMost(card = 100f, room = 420f, asked = 400f, big = true), 0.1f)
    }

    @Test fun aHeldBackPrSaysWhyAndAWaitingRowSaysWhat() {
        val p = DecisionPr(repo = "example/shop", number = 12, title = "feat(shop): sort the shelf by colour", base = "dev")
        assertEquals("Not in this merge: it's a draft", FaceModel.heldBack(p, "#12 isn't in this merge: it's a draft", null))
        assertEquals("Not in this merge: it has conflicts with dev", FaceModel.heldBack(p, "Merge #12 into dev", Pr(number = 12, mergeable = "conflicting")))
        assertEquals("Merged into dev", FaceModel.heldBack(p, "Merge #12 into dev", Pr(number = 12, state = "merged")))
        assertEquals("Not in this merge: it isn't ready", FaceModel.heldBack(p, "Merge #12 into dev", null))
        val two = Decision(id = "m", kind = "merge", title = "Merge 2 PRs", prs = listOf(p, p.copy(number = 13, title = "fix: the label printer")))
        assertEquals("Merge 2: Sort the shelf by colour", FaceModel.row(two))
        assertEquals("Merge: Sort the shelf by colour", FaceModel.row(two.copy(prs = listOf(p))))
        assertEquals("Which colour?", FaceModel.row(Decision(id = "q", kind = "question", title = "Which colour?")))
    }

    @Test fun theMergeSheetIsHeadedLikeItsCard() {
        assertEquals(FaceModel.Face("Sorts the shelf by colour", "The labels follow."), FaceModel.sheet("feat(shop): sort", 12, "Sorts the shelf by colour. The labels follow."))
        assertEquals(FaceModel.Face("Sort the shelf"), FaceModel.sheet("ABC-12 feat(shop): sort the shelf", 12, null))
        assertEquals(FaceModel.Face("Pull request #12"), FaceModel.sheet("", 12, ""))
    }

    @Test fun aBreakingChangeIsSaidOnce() {
        val b = "a breaking change (renames a to b, used by shop x.ts:18 in f and 2 more; renames the field c, used by app and 1 more)"
        assertEquals(emptyList<String>(), PrModel.withoutBreaking(listOf("Needs review: $b", "Breaking change: renames a to b.")))
        assertEquals(listOf("Needs review: a database migration (x.sql; y.sql); and 1 more"), PrModel.withoutBreaking(listOf("Needs review: a database migration (x.sql; y.sql); $b; and 1 more")))
        assertEquals(listOf("It merges into main: that ships to production."), PrModel.withoutBreaking(listOf("It merges into main: that ships to production.")))
    }

    /** The tower cuts a reviewer's words at a length, and that can fall inside a bracket: no reason after it may vanish. */
    @Test fun aWarningAfterAnUnclosedBracketStays() {
        val cut = "Needs review: a breaking change (total is gone, used by shop-web (src/Tot); deletes or overwrites data (old orders)"
        assertEquals(listOf(cut), PrModel.withoutBreaking(listOf(cut)))
        assertEquals(listOf("Needs review: deletes or overwrites data (old orders)"), PrModel.withoutBreaking(listOf("Needs review: a breaking change (total is gone); deletes or overwrites data (old orders)")))
    }

    @Test fun theTowersPickIsNotSaidTwice() {
        assertEquals("It reads at small sizes", FaceModel.pickWhy("the tower's pick: it reads at small sizes"))
        assertEquals("You said go for prod.", FaceModel.pickWhy("You said go for prod."))
        assertEquals("", FaceModel.pickWhy("the tower's pick"))
    }

    /** What the face leaves out is offered whole, also when nothing on it was cut by the screen. */
    @Test fun whatTheFaceLeavesOutIsInDetails() {
        val long = Decision(id = "d", kind = "raised", title = "The shelf map needs you", detail = "It opens on the wrong floor.\n\nIt has done so since Tuesday, and the labels are printed from it.")
        val face = FaceModel.face(long)
        assertEquals("It opens on the wrong floor.", face.summary)
        assertEquals(long.detail, FaceModel.more(long, face))
        val short = long.copy(detail = "It opens on the **wrong** floor.")
        assertNull(FaceModel.more(short, FaceModel.face(short)))
        val command = Decision(id = "d", kind = "permission", title = "Run a command", detail = "npm test\nnpm run lint")
        assertNull(FaceModel.more(command, FaceModel.face(command)))
    }

    @Test fun aHighRiskIsOnTheFace() {
        val d = Decision(id = "d", kind = "permission", title = "Run a command", scores = Scores(risk = "high", riskWhy = "it deletes rows in the live database"))
        assertEquals("High risk: it deletes rows in the live database.", FaceModel.warning(d))
        assertNull(FaceModel.warning(d.copy(scores = Scores(risk = "medium"))))
        assertNull(FaceModel.warning(d.copy(scores = null)))
    }

    /** One button for several merges says where they go, and which of them breaks something. */
    @Test fun aMergeOfSeveralNamesItsBranches() {
        fun p(n: Long, base: String, breaks: Boolean = false) = DecisionPr("o/app", n, base, impact = if (breaks) dev.herdertower.phone.api.PrImpact(reports = listOf(dev.herdertower.phone.api.ImpactReport("breaks", "x"))) else null)
        assertEquals(" into dev", FaceModel.oneBase(listOf(p(1, "dev"), p(2, "dev"))))
        assertEquals("", FaceModel.oneBase(listOf(p(1, "dev"), p(2, "main"))))
        assertEquals("the button has the branch, this line the PRs", "#1 and #2. In this order, after you confirm.", FaceModel.mergeWhy(listOf(p(1, "dev"), p(2, "dev"))))
        // One PR that breaks something says it above its button, where it doesn't scroll away.
        val one = Decision(kind = "merge", prs = listOf(p(3, "main", breaks = true)))
        assertEquals("Breaks something other code uses", FaceModel.warning(one))
        assertNull("a tower that doesn't look", FaceModel.warning(one, impact = false))
        assertNull("several say it on their button", FaceModel.warning(one.copy(prs = one.prs + p(4, "main"))))
        assertEquals("#3 breaks something other code uses. #1 and #2 into dev, then #3 into main. In this order, after you confirm.", FaceModel.mergeWhy(listOf(p(1, "dev"), p(2, "dev"), p(3, "main", breaks = true))))
    }

    /** A failed check behind a closed Details is a check nobody sees before merging. */
    @Test fun aFailedPlannedCheckIsNamed() {
        fun v(vararg states: String) = dev.herdertower.phone.api.PrValidation(checks = states.mapIndexed { i, s -> dev.herdertower.phone.api.PrCheck(id = "c$i", what = "Check number $i", status = s) })
        assertNull(FaceModel.failedCheck(null))
        assertNull(FaceModel.failedCheck(v("passed", "not_run")))
        assertEquals("A planned check failed: Check number 1", FaceModel.failedCheck(v("passed", "failed")))
        assertEquals("2 planned checks failed: Check number 0, and 1 more", FaceModel.failedCheck(v("failed", "passed", "failed")))
    }

    /** Every way the tower says how a card came back: its line stands as it is, or the exchange says it all; never both, never neither. */
    @Test fun howACardCameBackIsSaidOnce() {
        fun line(why: String, at: Long) = DecisionBack(why, at)
        val one = AskedBack(1, "is it tested?", 10)
        val told = one.copy(answer = "Yes.", by = "the tower", answeredMs = 20)
        val two = AskedBack(2, "who made it?", 15)
        val d = Decision(id = "d", kind = "question", title = "Ship it?")
        fun says(x: Decision) = (FaceModel.cameBack(x) != null) to FaceModel.shownExchange(x).map { it.n }

        assertEquals("never asked", false to emptyList<Int>(), says(d))
        assertEquals("it waits: the tower's line", true to emptyList<Int>(), says(d.copy(askedBack = listOf(one), again = line("Waiting for the answer to it, asked", 10))))
        assertEquals("answered: the exchange", false to listOf(1), says(d.copy(askedBack = listOf(told), again = line("You asked it: Yes.", 20))))
        assertEquals("one answered, one waits: the line has both", true to emptyList<Int>(), says(d.copy(askedBack = listOf(told, two), again = line("2. Waiting\n1. You asked", 20))))
        assertEquals("both answered", false to listOf(1, 2), says(d.copy(askedBack = listOf(told, two.copy(answer = "Anna.", answeredMs = 30)), again = line("1. You asked\n2. You asked", 30))))
        assertEquals("it reached nobody: that is said, with what was answered before", true to listOf(1), says(d.copy(askedBack = listOf(told, two), again = line("Your question reached nobody", 40))))
        assertEquals("taken back after the exchange", true to listOf(1), says(d.copy(askedBack = listOf(told), again = line("Your answer was taken back", 40))))
        assertEquals("on hold while it was read", true to emptyList<Int>(), says(d.copy(again = line("Your answer didn't go in: this was put on hold meanwhile. Typed", 9))))
        assertEquals("the last two on the face", listOf(2, 3), FaceModel.exchange(d.copy(askedBack = (1..3).map { told.copy(n = it) })).map { it.n })
        assertTrue("its line breaks stay", FaceModel.cameBack(d.copy(askedBack = listOf(told, two), again = line("2. Waiting\n1. You asked", 20)))!!.contains("\n"))
    }

    @Test fun theLineOfAnAnswerThatIsNotInYet() {
        val w = WaitingAnswer("q", "d", "t5", "shop", "Shop", "T", "Yes,\n open it.")
        assertEquals("Your answer goes in when shop's turn ends", AnswerLineModel.waits(w))
        assertEquals("Your answer goes in when t5's turn ends", AnswerLineModel.waits(w.copy(name = "")))
        assertEquals("Goes in after shop's turn", AnswerLineModel.waitsShort(w))
        // One that came back, or whose reply was lost.
        fun wrong(error: String) = AnswerLineModel.wrong(dev.herdertower.phone.api.Decision(id = "d1", error = error))
        assertEquals("An answer didn't go in", wrong("beds is typing"))
        assertEquals("nobody knows yet", "An answer may not have gone in", wrong(TowerSession.UNSURE))
        // With very large letters a line has room for a dozen of them.
        fun large(error: String) = AnswerLineModel.wrong(dev.herdertower.phone.api.Decision(id = "d1", error = error), large = true)
        assertEquals("Didn't go in" to "Maybe not in", large("beds is typing") to large(TowerSession.UNSURE))
        assertEquals("“Yes, open it.”", AnswerLineModel.says(w))
        assertNull(AnswerLineModel.back(TakenBack(takenBack = listOf("t5"))) { it })
        assertEquals("Taken back, but shop had it already.", AnswerLineModel.back(TakenBack(takenBack = listOf("t6"), wentIn = listOf("t5"))) { "shop" })
        assertEquals("Too late: your answer went in at 10:31.", AnswerLineModel.notBack(TowerSession.WentIn(5)) { "10:31" })
        assertEquals("Too late: your answer went in already.", AnswerLineModel.notBack(TowerSession.WentIn(null)))
        assertEquals("Too late: this is over already.", AnswerLineModel.notBack(dev.herdertower.phone.api.TowerApiException(404, "no_decision", "no")))
    }

    /** Typed on A, then B answered, which sends A, then B's Undo tapped twice: the second tap finds A's Undo in the same place, and that isn't meant. */
    @Test fun aSecondTapOnUndoDoesNotTakeTheAnswerBeforeBackToo() {
        val a = TowerSession.AnsweredHere(Decision(id = "a"), "is it tested?", atMs = 1_000)
        assertEquals("its own Undo stood there until it was sent", 1_000L, AnswerLineModel.sameUndo("a", a))
        assertEquals("another answer's Undo stood there", 0L, AnswerLineModel.sameUndo("b", a))
        assertEquals("none did", 0L, AnswerLineModel.sameUndo(null, a))
        // As it goes: A's Undo, B's Undo, then A's own line for a moment, on its way and without one.
        fun held(id: String, going: Boolean = false) = TowerSession.HeldAnswer(Decision(id = id), "Yes", 0, fromMs = 0, forMs = 4_000, going = going)
        val undo = UndoStood()
        undo.stands(held("a"))
        undo.stands(held("a", going = true))
        assertEquals("its own time ran out", 1_000L, AnswerLineModel.sameUndo(undo.of, a))
        undo.stands(held("b"))
        undo.stands(held("a", going = true))
        assertEquals("B's was the last Undo there", 0L, AnswerLineModel.sameUndo(undo.of, a))
    }

    @Test fun aQuestionNobodyGotIsNotSaidToBeAnswered() {
        val q = AskedBack(1, "is it tested?", 10)
        val a = TowerSession.AnsweredHere(Decision(id = "d"), "is it tested?", 1, asked = true)
        fun says(q: AskedBack, at: Long, large: Boolean = false) = AnswerLineModel.asked(Decision(id = "d", askedBack = listOf(q), again = DecisionBack("why", at)), a, large)
        assertEquals("Asked: is it tested?", says(q, 10))
        assertEquals("Your question reached nobody", says(q, 40))
        assertEquals("Nobody got it", says(q, 40, large = true))
        val told = q.copy(answer = "Yes.", answeredMs = 20)
        assertEquals("Your question is answered", says(told, 20))
        assertFalse("answered, and something else happened since", Decision(askedBack = listOf(told), again = DecisionBack("taken back", 40)).unheard)
        assertFalse("nothing asked", Decision(again = DecisionBack("asked again", 40)).unheard)
    }

    /** Later towers mark the question itself, and their line keeps the time it was asked: the time says nothing then. */
    @Test fun aQuestionThatReachedNobodySaysSoItself() {
        val asked = AskedBack(1, "is it tested?", 10)
        val lost = asked.copy(unreached = "The tower isn't running")
        fun card(at: Long, vararg q: AskedBack) = Decision(id = "d", askedBack = q.toList(), again = DecisionBack("why", at))
        fun here(words: String) = TowerSession.AnsweredHere(Decision(id = "d"), words, 1, asked = true)
        fun says(d: Decision, words: String = "is it tested?", large: Boolean = false) = AnswerLineModel.asked(d, here(words), large)

        assertEquals("Your question reached nobody", says(card(10, lost)))
        assertEquals("Nobody got it", says(card(10, lost), large = true))
        assertTrue(card(10, lost).unheard)
        assertEquals("reached after all: the mark goes", "Asked: is it tested?", says(card(10, asked)))
        assertEquals("Your question is answered", says(card(20, lost.copy(answer = "Yes.", answeredMs = 20))))

        // Two on one card: each has its own fate.
        val other = AskedBack(2, "who made it?", 15)
        assertEquals("the other one is lost, this one waits", "Asked: is it tested?", says(card(15, asked, other.copy(unreached = "no tower"))))
        assertEquals("Your question reached nobody", says(card(15, asked, other.copy(unreached = "no tower")), "who made it?"))
        val told = asked.copy(answer = "Yes.", answeredMs = 20)
        assertEquals("the first has its answer, the last asked reached nobody", "Your question reached nobody", says(card(20, told, other.copy(unreached = "no tower")), "who made it?"))
        assertEquals("Your question is answered", says(card(20, told, other.copy(unreached = "no tower"))))

        // The line of the tower has them all: it stands on the face, and nothing twice.
        assertTrue(FaceModel.cameBack(card(20, told, other.copy(unreached = "no tower"))) != null)
        assertEquals(emptyList<AskedBack>(), FaceModel.shownExchange(card(20, told, other.copy(unreached = "no tower"))))

        // The other one reached nobody after that: the line has a time of its own then, and says both.
        val both = card(40, told, other.copy(unreached = "no tower")).let { it.copy(again = it.again!!.copy(why = "1. You asked \"is it tested?\": Yes. Answered.\n2. Your question \"who made it?\" reached nobody (no tower). Asked")) }
        assertEquals("the first answer stands there once", emptyList<AskedBack>(), FaceModel.shownExchange(both))
        assertEquals("this one is answered all the same", "Your question is answered", says(both))
        assertEquals("Your question reached nobody", says(both, "who made it?"))
    }

    /** Before the new layout only the answer was told there: what an older tower says by the time stays on the card. */
    @Test fun theOldLayoutTellsItByTheMarkOnly() {
        val asked = AskedBack(1, "is it tested?", 10)
        val a = TowerSession.AnsweredHere(Decision(id = "d"), "is it tested?", 1, asked = true)
        fun heard(q: AskedBack, at: Long, by: TowerSession.AnsweredHere = a) = AnswerLineModel.heardOf(by, listOf(Decision(id = "d", askedBack = listOf(q), again = DecisionBack("why", at))))
        assertEquals(AnswerLineModel.Heard.Waits, heard(asked, 10))
        assertEquals(AnswerLineModel.Heard.Waits, heard(asked, 40))
        assertEquals(AnswerLineModel.Heard.Nobody, heard(asked.copy(unreached = "no tower"), 10))
        assertEquals(AnswerLineModel.Heard.Answered, heard(asked.copy(answer = "Yes.", answeredMs = 20), 20))
        assertEquals("an answer, no question", AnswerLineModel.Heard.Waits, heard(asked.copy(unreached = "no tower"), 10, a.copy(asked = false)))
        assertEquals("its card is gone", AnswerLineModel.Heard.Waits, AnswerLineModel.heardOf(a, emptyList()))
    }

    /** A card from further down is answered and asks something back: it waits its turn, the card that is open by then stays. */
    @Test fun aPickedCardThatComesBackDoesNotTakeThePlace() {
        val (a, b) = listOf("a", "b").map { Decision(id = it, kind = "question", title = it) }
        var picked: String? = "b"
        assertEquals("b", DecisionModel.focus(listOf(a, b), picked, "b").first?.id)
        picked = DecisionModel.stillPicked(picked, stood = "b", now = "a")
        assertNull(picked)
        assertEquals("a", DecisionModel.focus(listOf(a, b), picked, "a").first?.id)
        assertNull("the queue was empty in between", DecisionModel.stillPicked("b", stood = "b", now = null))
        assertEquals("opened from its notification before it is on the list", "b", DecisionModel.stillPicked("b", stood = "a", now = "a"))
        assertEquals("b", DecisionModel.stillPicked("b", stood = "b", now = "b"))
    }

    @Test fun whatAnAnswerWasCalledFirstIsALineOfItsOwn() {
        assertEquals("First called: (b)" to "the tests pass", FaceModel.reason("First called: (b)\nthe tests pass"))
        assertEquals("In other words: Prices first" to "", FaceModel.reason("In other words: Prices first"))
        assertEquals("a reason in two lines is just that", "" to "the tests pass\nand it is smaller", FaceModel.reason("the tests pass\nand it is smaller"))
        assertEquals("" to "", FaceModel.reason(""))
    }

    /** Nobody says yes to a delete they can't read to its end: what stands whole nowhere else on the card is its headline, whole. */
    @Test fun aQuestionInItsOwnWordsIsNotCut() {
        val own = "Shall I delete the 14 old label files in the shed folder, which nothing reads since the move in spring, now that the backup is done?"
        val d = Decision(kind = "question", title = own, asked = "")
        assertEquals(Int.MAX_VALUE, FaceModel.headLines(d, own, warned = false))
        assertEquals("a tower that doesn't tell, and a warning", Int.MAX_VALUE, FaceModel.headLines(d.copy(asked = null), own, warned = true))
        assertEquals("a tower that doesn't tell", 3, FaceModel.headLines(d.copy(asked = null), own, warned = false))
        assertEquals("it stands whole under the headline", 3, FaceModel.headLines(d.copy(asked = own), "Delete the old label files?", warned = true))
        assertEquals("a whole page is in Details", 3, FaceModel.headLines(d, own + own, warned = true))
        assertEquals("a merge says what it does", 3, FaceModel.headLines(d.copy(kind = "merge"), own, warned = true))
    }

    /** "As before" has a line under an answer only when it is a big one: what it was called first needs that line on each of them. */
    @Test fun anAnswerWithItsFirstNameIsABigOne() {
        val d = Decision(kind = "question", title = "Which plan?", options = listOf(
            dev.herdertower.phone.api.DecisionOption("Wood", why = "reads well"), dev.herdertower.phone.api.DecisionOption("Plastic", pick = true), dev.herdertower.phone.api.DecisionOption("Leave them", why = "no work")))
        assertEquals(listOf(2), DecisionModel.smallAnswers(d))
        assertEquals(emptyList<Int>(), DecisionModel.smallAnswers(d.copy(options = d.options.map { it.copy(why = "First called: (c)") })))
    }
}
