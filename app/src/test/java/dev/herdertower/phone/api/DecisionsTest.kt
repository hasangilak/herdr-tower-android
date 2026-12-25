package dev.herdertower.phone.api

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Decisions as the tower sends them (herder-tower docs/quiet-tower.md, "Step 11"), and the same queue made from an older tower's questions and PRs. */
class DecisionsTest {
    private val body = """{"decisions":[
        {"id":"d1","key":"raised:sandbox:prod-read","kind":"permission","space":"sandbox",
         "sessions":[{"address":"s1","name":"eyzflow"},{"address":"s2","name":"mediaroom"},{"address":"s3","name":""}],"waiting":3,
         "title":"Allow one read of the production database","why":"Production data",
         "options":[{"label":"Allow once","why":"","pick":true},{"label":"No","why":"","pick":false}],
         "prs":[],"question_id":null,"first_ms":1000,"last_ms":2000,"count":2,"state":"open","new_field":{"x":1}},
        {"id":"d2","key":"merge:o/app","kind":"merge","space":"isa","sessions":[],"waiting":0,"title":"2 pull requests ready to merge","why":"Merge",
         "options":[{"label":"Merge both, dev first","pick":true}],
         "prs":[{"repo":"o/app","number":1273,"base":"dev","checks":"pass"},{"repo":"o/app","number":1277,"base":"main","checks":"fail"}],
         "question_id":null,"first_ms":500,"last_ms":500,"count":1,"state":"answering"}
    ]}"""

    /** As `GET /v1/decisions` answered in the walkthrough (docs/mobile-api-quiet-walkthrough.md, section 4). */
    private val walked = """{"space":null,"count":1,"decisions":[{"id":"d702e971f5cd1","key":"raise:fix-login:tabs or a sidebar for the settings","kind":"choice",
        "space":"fix-login","sessions":[{"address":"t3","name":"fix login eyzflow","waiting":true},{"address":"t4","name":"fix login mediaroom","waiting":false}],
        "waiting":1,"title":"Tabs or a sidebar for the settings?","why":"design",
        "options":[{"label":"Tabs","why":"matches the mock","pick":true},{"label":"A sidebar","why":"more room for later sections","pick":false}],
        "pick":"Tabs","prs":[],"question_id":null,"task":null,"first_ms":1794369735747,"last_ms":1794369737382,"count":2,"state":"open","muted":false}]}"""

    @Test fun readsTheWalkthroughsQueue() {
        val r = TowerJson.decodeFromString(DecisionsResponse.serializer(), walked)
        assertNull(r.space)
        assertEquals(1, r.count)
        val d = r.decisions.single()
        assertEquals("Tabs", d.pick)
        assertEquals(listOf(true, false), d.sessions.map { it.waiting })
        assertFalse(d.muted)
        assertTrue(d.open && d.live)
        // A merge's PR as the decision lists it: what the confirm and merge calls need, and its chip's gate.
        val pr = TowerJson.decodeFromString(DecisionPr.serializer(), """{"key":"o/app#12","repo":"o/app","number":12,"base":"dev","title":"Fix it",
            "url":"https://github.com/o/app/pull/12","checks":"fail","note":"1 check failing: lint","session":"t58",
            "merge":{"can":true,"blocked":null,"needs_override":"1 check failing: lint.","warnings":[]}}""")
        assertEquals("o/app#12", pr.key)
        assertEquals("1 check failing: lint", pr.note)
        assertEquals("1 check failing: lint.", pr.merge?.needsOverride)
        // With scores, each of a merge's PRs says whether it needs review.
        val scored = TowerJson.decodeFromString(DecisionPr.serializer(), """{"key":"o/app#12","repo":"o/app","number":12,"base":"dev","score":{"needs_review":false,"line":"Low risk: no migration"}}""")
        assertEquals("Low risk: no migration", scored.score?.line)
        assertTrue(DecisionsApi.failing(Decision(kind = "merge", prs = listOf(pr.copy(checks = "pass")))))
    }

    @Test fun aQuestionThatReachedNobodyIsReadWithAndWithoutItsMark() {
        fun card(mark: String) = TowerJson.decodeFromString(Decision.serializer(), """{"id":"d1","kind":"question","title":"Ship it?","again":{"why":"line","at_ms":10},
            "asked_back":[{"n":1,"words":"is it tested?","at_ms":10,"answer":"","by":"","answered_ms":null$mark}]}""")
        val marked = card(""","unreached":"The tower isn't running"""")
        assertTrue(marked.unheard)
        assertEquals("The tower isn't running", marked.askedBack.single().unreached)
        for (none in listOf("", ""","unreached":""""", ""","unreached":null""")) {
            assertFalse("none: $none", card(none).askedBack.single().nobody)
            assertFalse("its line has the question's own time: it waits", card(none).unheard)
            assertTrue("a tower before that: another time", card(none).copy(again = DecisionBack("line", 40)).unheard)
        }
    }

    /** The tower's line for it has the time that was found out, which is no question's: the reason in its words tells whose it is. */
    @Test fun theLineAboutAQuestionNobodyGotIsStillAboutTheirQuestion() {
        val lost = AskedBack(1, "is it tested?", 10, unreached = "The tower isn't running. Start it with tower up.")
        val seen = Decision(id = "d1", again = DecisionBack("Waiting for the answer to \"is it tested?\", asked", 10), askedBack = listOf(lost.copy(unreached = "")))
        val line = "Your question \"is it tested?\" reached nobody (The tower isn't running. Start it with tower up). Asked"
        val now = seen.copy(again = DecisionBack(line, 40), askedBack = listOf(lost))
        assertTrue(now.againIsTheirQuestion)
        assertTrue("the same question to the user: a held answer goes in", DecisionsApi.sameAsking(seen, now))
        assertTrue("with the question's own time too", now.copy(again = DecisionBack(line, 10)).againIsTheirQuestion)
        // What really asks again has other words, and says so.
        val again = now.copy(again = DecisionBack("Asked again: you answered No", 40))
        assertFalse(again.againIsTheirQuestion)
        assertFalse(DecisionsApi.sameAsking(seen, again))
        // A reason of nothing stands in every line.
        for (none in listOf(".", " . ", "...")) assertFalse("'$none'", again.copy(askedBack = listOf(lost.copy(unreached = none))).againIsTheirQuestion)
        assertFalse("answered since", now.copy(askedBack = listOf(lost.copy(answer = "Yes.", answeredMs = 30))).againIsTheirQuestion)
    }

    @Test fun aMutedSpacesDecisionIsLeftOutOfTheMainQueue() {
        val all = listOf(Decision(id = "a"), Decision(id = "b", muted = true), Decision(id = "c", state = "answering"))
        assertEquals(listOf("a", "c"), DecisionsApi.main(all).map { it.id })
        // Over already: the 409 says how, and the card goes without a "couldn't answer".
        val closed = TowerApiException(409, "closed", "d1 is answered already", extra = TowerJson.parseToJsonElement("""{"code":"closed","state":"dismissed"}""") as kotlinx.serialization.json.JsonObject)
        assertEquals("dismissed", DecisionsApi.closedBy(closed))
        assertEquals("answered", DecisionsApi.closedBy(TowerApiException(409, "closed", "over")))
        assertNull(DecisionsApi.closedBy(TowerApiException(409, "stopped", "the typing stopped")))
        assertEquals("It was dismissed already.", DecisionsApi.closedWords("dismissed"))
    }

    @Test fun readsTheQueueAsTheContractGivesIt() {
        val list = TowerJson.decodeFromString(DecisionsResponse.serializer(), body).decisions
        assertEquals(listOf("d1", "d2"), list.map { it.id })
        val d = list[0]
        assertEquals("permission", d.kind)
        assertEquals("sandbox", d.space)
        assertEquals(3, d.waiting)
        assertEquals(listOf("eyzflow", "mediaroom", "s3"), d.sessions.map { it.label })
        assertEquals(listOf(DecisionOption("Allow once", "", true), DecisionOption("No", "", false)), d.options)
        assertNull(d.questionId)
        assertTrue(d.open && d.live && !d.legacy)
        assertEquals(2, d.count)
        val m = list[1]
        assertFalse("being answered: not to tap again", m.open)
        assertTrue(m.live)
        assertEquals("https://github.com/o/app/pull/1277", m.prs[1].url)
        assertEquals(PrRef("o", "app", 1273), m.prs[0].ref)
        assertTrue("a failing check: merging takes a second yes", DecisionsApi.failing(m))
        assertFalse(DecisionsApi.failing(d))
    }

    @Test fun anEventCarriesTheListOrOnlySaysItChanged() {
        assertEquals(2, DecisionsApi.event(body)!!.decisions.size)
        assertEquals(listOf("d9"), DecisionsApi.event("""[{"id":"d9","title":"x"}]""")!!.decisions.map { it.id })
        assertEquals(emptyList<Decision>(), DecisionsApi.event("""{"decisions":[]}""")!!.decisions)
        // The event: every open one, a muted space's marked, and the badge.
        val e = DecisionsApi.event("""{"count":0,"decisions":[{"id":"d702e971f5cd1","state":"open","muted":true}]}""")!!
        assertEquals(0, e.count)
        assertTrue(e.decisions.single().muted)
        // Nothing to read from: the queue is asked for again.
        assertNull(DecisionsApi.event("{}"))
        assertNull(DecisionsApi.event("""{"changed":true}"""))
        assertNull(DecisionsApi.event("not json"))
    }

    @Test fun theAnswerBodies() {
        assertEquals("""{"choice":1}""", DecisionsApi.choiceBody(1))
        assertEquals("""{"choice":1,"label":"Not yet"}""", DecisionsApi.choiceBody(1, "Not yet"))
        assertEquals("""{"other":"only the read, \"once\""}""", DecisionsApi.otherBody("only the read, \"once\""))
        // How long the answer had stood still when it was pressed: only said when it is known.
        assertEquals("""{"choice":1,"label":"Not yet","shown_ms":812}""", DecisionsApi.choiceBody(1, "Not yet", 812))
        assertEquals("""{"other":"later","shown_ms":4000}""", DecisionsApi.otherBody("later", 4_000))
    }

    /** Words on a merge card: `{"other"}` for all its PRs, `"pr"` added for one of several; the tower's 200 keeps it open with its notes. */
    @Test fun wordsOnAMergeCardForItsPrs() {
        assertEquals("""{"other":"also rename the filter"}""", DecisionsApi.prNoteBody("also rename the filter"))
        assertEquals("""{"other":"squash the fixups","pr":"o/app#988"}""", DecisionsApi.prNoteBody("squash the fixups", "o/app#988"))
        assertEquals("""{"other":"x"}""", DecisionsApi.prNoteBody("x", " "))
        val r = TowerJson.decodeFromString(DecisionAnswered.serializer(), """{"ok":true,"id":"d1","state":"open","note":"squash the fixups","prs":["o/app#988"],"to":["t1qy"],"sent":[{"session":"t1qy","queue_id":"q1","sent":false}],"errors":[]}""")
        assertEquals(Triple("open", listOf("o/app#988"), listOf("t1qy")), Triple(r.state, r.prs, r.to))
        val d = TowerJson.decodeFromString(Decision.serializer(), """{"id":"d1","kind":"merge","state":"open","notes":[{"text":"squash the fixups","prs":["o/app#988"],"to":["t1qy"],"by":"mac","at_ms":5000}]}""")
        assertTrue(d.open)
        assertEquals(PrNote("squash the fixups", listOf("o/app#988"), listOf("t1qy"), "mac", 5000), d.notes.single())
        assertEquals(emptyList<PrNote>(), TowerJson.decodeFromString(Decision.serializer(), """{"id":"d2","kind":"merge"}""").notes)
    }

    /** What a button sends beyond its words: read off the card, found by its place or its PR, and sent back as it was shown. */
    @Test fun anAnswerSaysWhatItsCardSaidThatItSends() {
        fun card(sends: String) = TowerJson.decodeFromString(Decision.serializer(), """{"id":"d1","kind":"choice","options":[{"label":"Yes"},{"label":"Not yet"}],"question_id":"q7"$sends}""")
        val d = card(""","sends":[{"question":"","choice":0,"label":"Yes","text":"Yes.\nAnd tell the kitchen.","note":""}]""")
        assertEquals("Yes.\nAnd tell the kitchen.", DecisionsApi.sendsOf(d, 0).single().text)
        assertEquals("one without an entry sends its words", emptyList<DecisionSends>(), DecisionsApi.sendsOf(d, 1))
        assertEquals("""{"choice":0,"label":"Yes","sends":"Yes.\nAnd tell the kitchen.","shown":"q7","shown_ms":812}""", DecisionsApi.choiceBody(0, "Yes", 812, DecisionsApi.said(d, 0)))
        assertEquals("said too: it had none", """{"choice":1,"label":"Not yet","sends":"","shown":"q7"}""", DecisionsApi.choiceBody(1, "Not yet", said = DecisionsApi.said(d, 1)))
        assertEquals("every button says all it sends", """{"choice":0,"label":"Yes","sends":"","shown":"q7"}""", DecisionsApi.choiceBody(0, "Yes", said = DecisionsApi.said(card(""","sends":[]"""), 0)))
        assertEquals("a tower that doesn't tell isn't told either", """{"choice":0,"label":"Yes","shown":"q7"}""", DecisionsApi.choiceBody(0, "Yes", said = DecisionsApi.said(card(""), 0)))
        assertEquals("""{"other":"Friday","shown":"q7"}""", DecisionsApi.otherBody("Friday", shown = "q7"))
        // Several questions: a list, in their order; an entry whose number has no answer on the card is nobody's.
        // (As the tower's own test has them: the first answer says all of the first question's, not of the second's.)
        fun entry(tab: Int, n: Int, question: String, label: String, text: String) = """{"question":"$question","tab":$tab,"choice":$n,"label":"$label","text":"$text","note":""}"""
        val blue = entry(1, 0, "Which colour?", "Blue", "Blue, and change the shop to it.")
        val two = card(",\"sends\":[" + listOf(
            entry(0, 1, "Shall I open it to guests?", "Not yet", "Not yet. Close the old page too."),
            entry(0, 2, "Shall I open it to guests?", "Ask me again tomorrow", "Wait until tomorrow, then ask again."), blue).joinToString(",") + "]")
        assertEquals("""{"choice":0,"sends":"Blue, and change the shop to it.","shown":"q7"}""", DecisionsApi.choiceBody(0, said = DecisionsApi.said(two, 0)))
        assertEquals("Not yet. Close the old page too.", DecisionsApi.sentWith(two, 1).single())
        assertEquals(emptyList<DecisionSends>(), DecisionsApi.sendsOf(two, 2))
        val both = card(",\"sends\":[$blue," + entry(0, 0, "Shall I open it to guests?", "Yes", "Yes, open it.") + "]")
        assertEquals("""{"choice":0,"sends":["Yes, open it.","Blue, and change the shop to it."],"shown":"q7"}""", DecisionsApi.choiceBody(0, said = DecisionsApi.said(both, 0)))
        // A PR's own button has its entry by the PR, and is no answer's.
        val merge = card(""","sends":[{"question":"o/app#12","label":"Resolve conflicts","text":"Merge dev in."}]""")
        assertEquals("Merge dev in.", DecisionsApi.sendsOf(merge, "o/app#12")?.text)
        assertEquals(null, DecisionsApi.sendsOf(merge, "o/app#13"))
        assertEquals(emptyList<DecisionSends>(), DecisionsApi.sendsOf(merge, 0))
    }

    /** The tower from 24c1c47: a short title with the whole in title_full, asked again, a count, and the tower's own hold. */
    @Test fun readsTheQueueReviewsFields() {
        val d = TowerJson.decodeFromString(Decision.serializer(), """{"id":"d1","kind":"choice","title":"Roll it out to 10% first?","title_full":"Roll it out to 10% first? The flag is ready.",""" +
            """"detail":"The flag is ready.\n\nflag: checkout_v2","count":2,"again":{"why":"Asked again: you answered \"10% first\"","at_ms":7000},""" +
            """"options":[{"label":"Everyone","pick":false},{"label":"10% first","pick":true},{"label":"Monday","pick":false}]}""")
        assertEquals("Roll it out to 10% first?", d.title)
        assertEquals("Roll it out to 10% first? The flag is ready.", d.titleFull)
        assertEquals(2, d.count)
        assertEquals(DecisionBack("Asked again: you answered \"10% first\"", 7000), d.again)
        assertEquals("the pick first, the rest as given", listOf(1, 0, 2), DecisionsApi.answerOrder(d))
        assertEquals("a merge keeps its order", listOf(0, 1, 2), DecisionsApi.answerOrder(d.copy(kind = "merge")))
        assertEquals(listOf(0, 1), DecisionsApi.answerOrder(d.copy(options = listOf(DecisionOption("A"), DecisionOption("B")))))
        val raise = TowerJson.decodeFromString(Decision.serializer(), """{"id":"d2","kind":"raised","hold":{"reason":"until its PR's merge card: the merge is asked there","by":"tower","since_ms":1}}""")
        assertTrue(raise.held && raise.heldByTower)
        assertFalse(d.heldByTower)
        assertEquals(null, d.copy(again = null).again)
    }

    @Test fun whatWaitsAndForHowLong() {
        val now = 100 * 60_000L
        assertEquals("3 sessions wait", DecisionsApi.stake(Decision(waiting = 3)))
        assertEquals("1 session waits", DecisionsApi.stake(Decision(waiting = 1)))
        assertEquals("Nothing is blocked", DecisionsApi.stake(Decision(waiting = 0)))
        assertEquals("2 min", DecisionsApi.waited(Decision(firstMs = now - 2 * 60_000), now))
        assertEquals("just now", DecisionsApi.waited(Decision(firstMs = now - 20_000), now))
        assertEquals("1 h 5 min", DecisionsApi.waited(Decision(firstMs = now - 65 * 60_000), now))
        assertEquals("", DecisionsApi.waited(Decision(firstMs = 0), now))
    }

    @Test fun theQueuesOrderIsSessionsTimesMinutesThenTheOldest() {
        val now = 100 * 60_000L
        fun d(id: String, waiting: Int, mins: Long) = Decision(id = id, waiting = waiting, firstMs = now - mins * 60_000)
        // The design's own three: 3 x 2 = 6, 1 x 4 = 4, 0 x 31 = 0.
        assertEquals(listOf("db", "pick", "pr"), DecisionsApi.order(listOf(d("pr", 0, 31), d("pick", 1, 4), d("db", 3, 2)), now).map { it.id })
        // The same weight: the one that waited longer first.
        assertEquals(listOf("old", "new"), DecisionsApi.order(listOf(d("new", 0, 3), d("old", 0, 9)), now).map { it.id })
    }

    // A tower from before decisions

    private fun option(label: String) = QuestionOption(label)
    private fun rec(label: String, why: String, choice: Int) = Recommendation(label, why, JsonPrimitive(choice))

    private val permission = Question(
        id = "q2", session = "t5", name = "web", kind = "claude-permission", title = "Run a command", detail = "rm -rf build/",
        tabs = listOf(QuestionTab(question = "Do you want to proceed?", options = listOf(option("Yes"), option("Yes, and don't ask again"), option("No")))),
        recommendations = listOf(TabRecommendations(0, listOf(rec("No", "it deletes the build folder", 2), rec("Yes", "it's generated anyway", 0)))),
        decision = "escalate", reason = "deleting files", atMs = 5000,
    )
    private val three = Question(
        id = "q1", session = "t3", name = "api", kind = "claude-ask", title = "3 questions: Database, Features, Deploy",
        tabs = listOf(QuestionTab(question = "Which database?"), QuestionTab(question = "Which features?"), QuestionTab(question = "Deploy?")),
        decision = "escalate", atMs = 4000,
    )

    @Test fun aQuestionLeftToTheUserIsADecision() {
        val d = DecisionsApi.ofQuestion(permission, "Storefront")
        assertEquals("legacy-q:q2", d.id)
        assertTrue(d.legacy)
        assertEquals("permission", d.kind)
        assertEquals("Storefront", d.space)
        assertEquals("Run a command", d.title) // not "Do you want to proceed?"
        assertEquals("rm -rf build/", d.detail)
        assertEquals("Permission", d.why)
        assertEquals(1, d.waiting)
        assertEquals("q2", d.questionId)
        // The tower's recommendations are the answers, its first the pick.
        assertEquals(listOf(DecisionOption("No", "it deletes the build folder", true), DecisionOption("Yes", "it's generated anyway", false)), d.options)
        assertEquals("q2", DecisionsApi.legacyQuestionId(d.id))
        assertNull(DecisionsApi.legacyQuestionId("d-db"))
    }

    @Test fun aSetOfSeveralQuestionsHasNoAnswersToTap() {
        val d = DecisionsApi.ofQuestion(three, "Storefront")
        assertEquals(emptyList<DecisionOption>(), d.options)
        assertEquals("3 questions", d.why)
        assertEquals("3 questions: Database, Features, Deploy", d.title)
    }

    @Test fun beforeTheBrainRecommendsAShortChoiceOffersItsOwnOptions() {
        val d = DecisionsApi.ofQuestion(permission.copy(recommendations = null), "")
        assertEquals(listOf("Yes", "Yes, and don't ask again", "No"), d.options.map { it.label })
        assertTrue(d.options.none { it.pick })
        // A plain text question has nothing to tap until then.
        val text = Question(id = "q3", kind = "text", tabs = listOf(QuestionTab(question = "Open the PR now?", allowsOther = true)), decision = "escalate")
        assertEquals(emptyList<DecisionOption>(), DecisionsApi.ofQuestion(text, "").options)
        assertEquals("Open the PR now?", DecisionsApi.ofQuestion(text, "").title)
    }

    @Test fun anAnswerTappedMeansTheRecommendationOrTheOptionOfThatName() {
        assertEquals(Choice.Pick(2), DecisionsApi.legacyChoice(permission, "No"))
        assertEquals(Choice.Pick(0), DecisionsApi.legacyChoice(permission, "Yes"))
        // Not recommended, but an option of the dialog.
        assertEquals(Choice.Pick(1), DecisionsApi.legacyChoice(permission, "Yes, and don't ask again"))
        assertNull(DecisionsApi.legacyChoice(permission, "Maybe"))
        assertNull("several questions: the stepper answers them", DecisionsApi.legacyChoice(three, "Postgres"))
        val own = permission.copy(recommendations = listOf(TabRecommendations(0, listOf(Recommendation("Own schema", "", buildJsonObject { put("other", "Postgres, own schema") })))))
        assertEquals(Choice.Own("Postgres, own schema"), DecisionsApi.legacyChoice(own, "Own schema"))
    }

    /** What a press sends to the dialog where the answer is called something else: read from that very choice, as a newer tower says it of its own cards. */
    @Test fun anAnswerSaysWhatItTypesOrPicks() {
        fun rec(label: String, choice: kotlinx.serialization.json.JsonElement) = Recommendation(label, "", choice)
        fun sends(vararg r: Recommendation, multi: Boolean = false) =
            permission.copy(tabs = permission.tabs.map { it.copy(multi = multi) }, recommendations = listOf(TabRecommendations(0, r.toList()))).let { q ->
                val d = DecisionsApi.ofQuestion(q, "")
                for (i in d.options.indices) assertEquals("the card and the press say the same", DecisionsApi.sentWith(d, i), DecisionsApi.sentWith(q, d.options[i].label))
                d.sends
            }
        fun entry(choice: Int, label: String, text: String) = dev.herdertower.phone.api.DecisionSends(tab = 0, choice = choice, label = label, text = text)
        val own = buildJsonObject { put("other", "Yes, and delete\nthe old folder too.") }
        assertEquals("the text to the letter", listOf(entry(1, "Go on", "Yes, and delete\nthe old folder too.")), sends(rec("Yes", JsonPrimitive(0)), rec("Go on", own)))
        assertEquals("an option under another name", listOf(entry(0, "Always", "Yes, and don't ask again")), sends(rec("Always", JsonPrimitive(1)), rec("No", JsonPrimitive(2))))
        val two = buildJsonObject { put("options", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(0), JsonPrimitive(2)))); put("other", "and the logs") }
        assertEquals(listOf(entry(0, "Both", "Yes \u00b7 No \u00b7 and the logs")), sends(rec("Both", two), multi = true))
        // The same words, but for spaces and a full stop: nothing to add.
        assertEquals(emptyList<Any>(), sends(rec("Not  now", buildJsonObject { put("other", "Not now.") })))
        assertEquals("the dialog's own options", emptyList<Any>(), DecisionsApi.ofQuestion(permission.copy(recommendations = null), "").sends)
        assertEquals("several questions: the page answers them", emptyList<Any>(), DecisionsApi.ofQuestion(three, "").sends)
    }

    @Test fun theStatesOfAQuestionCarryOver() {
        fun state(status: String) = DecisionsApi.ofQuestion(permission.copy(status = status, error = "the dialog moved on"), "").let { it.state to it.error }
        assertEquals("open" to null, state("open"))
        assertEquals("answering" to null, state("answering"))
        assertEquals("answering" to null, state("queued"))
        // The typing stopped half way: still open (the user answers again), and it says why.
        assertEquals("open" to "the dialog moved on", state("failed"))
    }

    private fun pr(n: Long, base: String, repo: String = "o/app", space: String? = "isa", waiting: Boolean = true, state: String = "open", checks: String = "passing", found: Long = 100) =
        Pr(key = "$repo#$n", repo = repo, number = n, title = "pr $n", base = base, state = state, checks = PrChecks(checks), session = "t9", name = "mediaroom", space = space, waiting = waiting, foundMs = found, checkedMs = found + 1)

    @Test fun theWaitingPrsOfOneRepoInOneSpaceAreOneMergeDevBeforeMain() {
        val d = DecisionsApi.ofPrs("isa", "o/app", listOf(pr(1277, "main", found = 300), pr(1273, "dev", found = 200, checks = "failing")))
        assertEquals("legacy-m:isa|o/app", d.id)
        assertEquals("merge", d.kind)
        assertEquals("2 pull requests ready to merge", d.title)
        assertEquals("Merge", d.why)
        assertEquals(0, d.waiting) // their sessions ended their turn: nothing is blocked
        assertEquals(listOf(Triple(1273L, "dev", "fail"), Triple(1277L, "main", "pass")), d.prs.map { Triple(it.number, it.base, it.checks) })
        // What the merge sheet needs comes along: the PR's key, title and gate.
        assertEquals(listOf("o/app#1273", "o/app#1277"), d.prs.map { it.key })
        assertEquals("pr 1273", d.prs[0].title)
        assertEquals(200L, d.firstMs)
        assertEquals(emptyList<DecisionOption>(), d.options) // each is merged from its own row, through the sheet that looks first
        assertEquals("Merge #7: pr 7", DecisionsApi.ofPrs("isa", "o/app", listOf(pr(7, "dev"))).title)
    }

    @Test fun theQueueOfAnOlderTower() {
        val auto = permission.copy(id = "q8", decision = "auto")
        val undecided = permission.copy(id = "q9", decision = null)
        val answered = permission.copy(id = "q7", status = "answered")
        val prs = listOf(pr(1273, "dev"), pr(1277, "main"), pr(5, "dev", repo = "o/web"), pr(6, "dev", waiting = false), pr(8, "dev", state = "merged"), pr(9, "dev", space = null))
        val now = 10 * 60_000L
        val q = DecisionsApi.fromLegacy(listOf(permission, three, auto, undecided, answered), prs, { if (it == "t9") "Infra" else "Storefront" }, now)
        // Only what the tower leaves to the user; the tower's own answers and what it hasn't decided on stay out.
        assertEquals(setOf("legacy-q:q2", "legacy-q:q1", "legacy-q:q7", "legacy-m:isa|o/app", "legacy-m:isa|o/web", "legacy-m:Infra|o/app"), q.map { it.id }.toSet())
        // One just answered stays until the tower closes it, as answered: it doesn't count as the user's any more.
        assertEquals("answered", q.first { it.id == "legacy-q:q7" }.state)
        assertEquals(5, q.count { it.open })
        val open = q.filter { it.open }
        assertEquals("the questions (a session waits on each) come before the merges", listOf("question", "permission"), open.take(2).map { it.kind })
        assertEquals(listOf("Storefront", "Storefront"), open.take(2).map { it.space })
        assertEquals(2, q.first { it.id == "legacy-m:isa|o/app" }.prs.size)
    }

    @Test fun anAnswerIsForTheQuestionThatWasOnTheScreen() {
        val seen = Decision(id = "d1", kind = "permission", title = "Run the tidy-up…", detail = "It sorts the shelf.")
        assertTrue(DecisionsApi.sameQuestion(seen, seen))
        assertTrue("words that were only added", DecisionsApi.sameQuestion(seen, seen.copy(titleFull = "Run the tidy-up now?", full = "All of it", summary = "Sorts", count = 2)))
        assertFalse("another question", DecisionsApi.sameQuestion(seen, seen.copy(title = "Empty the shelf?")))
        assertFalse("another command", DecisionsApi.sameQuestion(seen.copy(full = "sort"), seen.copy(full = "sort --all")))
        // The tower words it anew: its title and its whole title are the new words then, and `asked` has the first ones.
        val codes = seen.copy(title = "S2-04 as (b)?", titleFull = "S2-04 as (b)?", asked = "")
        val worded = codes.copy(title = "Who gets the gift note?", titleFull = "Who gets the gift note?", asked = "S2-04 as (b)?")
        assertTrue("other words for it", DecisionsApi.sameQuestion(codes, worded) && DecisionsApi.sameQuestion(worded, codes))
        assertTrue("and others again", DecisionsApi.sameQuestion(worded, worded.copy(title = "Who gets the note?", titleFull = "Who gets the note?")))
        assertFalse("another question in the same words' place", DecisionsApi.sameQuestion(worded, worded.copy(asked = "S2-05 as (b)?")))
        assertFalse("another question, not worded anew", DecisionsApi.sameQuestion(worded, codes.copy(title = "S2-05 as (b)?", titleFull = "S2-05 as (b)?")))
        assertFalse("asked again", DecisionsApi.sameQuestion(seen, seen.copy(again = DecisionBack(atMs = 7))))
        val risk = Scores(risk = "low", riskWhy = "", confidence = 0.9, brainConfidence = 0.9, decided = "escalate", decidedWhy = "", line = "")
        assertFalse("the risk turned out high", DecisionsApi.sameQuestion(seen.copy(scores = risk), seen.copy(scores = risk.copy(risk = "high"))))
    }

    private val asked = AskedBack(n = 1, words = "is it tested?", atMs = 10)

    @Test fun whatBecomesOfTheUsersQuestionAsksNothingAnew() {
        val seen = Decision(id = "d", kind = "question", title = "Ship it?")
        val waits = seen.copy(askedBack = listOf(asked), again = DecisionBack("Waiting for the answer", 10))
        val told = seen.copy(askedBack = listOf(asked.copy(answer = "Yes.", answeredMs = 20)), again = DecisionBack("You asked", 20))
        assertTrue(DecisionsApi.sameQuestion(seen, waits) && DecisionsApi.sameQuestion(waits, told) && DecisionsApi.sameQuestion(seen, told))
        assertFalse("asked again after it closed", DecisionsApi.sameQuestion(told, told.copy(again = DecisionBack("Asked again: you answered Yes", 30))))
        assertFalse(DecisionsApi.sameQuestion(seen, seen.copy(again = DecisionBack("Asked again", 30))))
        assertNull("it waits", waits.news)
        assertEquals("Yes.", told.news?.answer)
        assertNull("something else happened since", told.copy(again = DecisionBack("Your answer was taken back", 30)).news)
    }

    /** The Mac's own list and test, so both show the same lines. */
    @Test fun theAnswersThatWaitAreTheUsersOneForEachCard() {
        fun w(q: String, d: String?, space: String, own: Boolean = false) = WaitingAnswer(q, d, "t5", "shop", space, "O", "Yes", own)
        val all = listOf(w("q1", "d1", "Shop"), w("q2", "d1", "Shop"), w("q3", null, "Docs"), w("q4", "d4", "Shop", own = true), w("", "d5", "Shop"))
        assertEquals(listOf("d1", "q3"), DecisionsApi.waitingAnswers(all).map { it.target })
        assertEquals(listOf("q3"), DecisionsApi.waitingAnswers(all, "docs").map { it.target })
    }

    @Test fun aTowerThatKnowsNeitherSendsNeither() {
        val d = TowerJson.decodeFromString(Decision.serializer(), """{"id":"d","title":"T"}""")
        assertTrue(d.askedBack.isEmpty() && d.news == null)
        assertNull(TowerJson.decodeFromString(TowerState.serializer(), """{"phase":"idle"}""").answersWaiting)
        assertFalse(TowerJson.decodeFromString(DecisionAnswered.serializer(), """{"id":"d"}""").reading)
    }

    /** What the tower keeps of a card proves that an answer whose reply was lost is in, or that it isn't. */
    @Test fun whatACardWasAnsweredWith() {
        fun took(d: Decision, words: String) = DecisionsApi.took(d, words, emptySet())
        val d = Decision(id = "d1", state = "answered", by = "phone:p1", answer = "Green,  but darker")
        assertEquals(true, took(d, "Green, but darker\n"))
        assertEquals("another phone, or cut", null, took(d, "Green"))
        assertEquals(false, took(d.copy(by = "mac"), "Green"))
        assertEquals(null, took(d.copy(by = ""), "Green"))
        assertEquals(false, took(d.copy(state = "open", answer = ""), "Green"))
        assertEquals("a phone's answer was going in before it was put away: maybe this one", null, took(d.copy(state = "dismissed"), "Green, but darker"))
        assertEquals(null, took(d.copy(state = "dismissed", questionId = "q1"), "Green"))
        for (by in listOf("", "mac")) assertEquals("put away, and no phone had answered: '$by'", false, took(d.copy(state = "dismissed", by = by), "Green"))
        assertEquals(null, took(d, ""))
    }

    /** The tower writes some answers down in its own words, and a file's place beside the words it was sent with. */
    @Test fun anAnswerInTheTowersWritingIsTheSame() {
        fun took(answer: String, words: String) = DecisionsApi.took(Decision(id = "d1", state = "answered", by = "phone:p1", answer = answer), words, emptySet())
        assertEquals(true, took("try again", "Try again"))
        assertEquals(true, took("dropped", "Drop it"))
        assertEquals(true, took("Yes", "yes."))
        assertEquals("another one", null, took("dropped", "Drop"))
        assertEquals("a longer one", null, took("Yes, but later", "Yes"))
        assertEquals(true, took("[Image #1] Like this [attached: /a/x.png]", "Like this"))
        val set = Decision(id = "d2", state = "answered", questionId = "q1", answer = "Beds: like this.; Paths: No bark")
        assertEquals("a set's too", true, DecisionsApi.took(set, "Like this\n\nno bark", emptySet(), listOf("Beds", "Paths")))
        // Waiting for its session's turn.
        fun says(answer: String, words: String) = DecisionsApi.says(WaitingAnswer(question = "q1", answer = answer), words)
        assertTrue(says("[Image #1] Like this [attached: /a/x.png]", "Like this"))
        assertTrue(says("[Image #1] [File #2: a b.pdf] 1. Like this\n2. No bark [attached: /a/x.png | /a/a b.pdf]", "Like this\n\nNo bark"))
        assertTrue("their own brackets", says("[sic] like this", "[sic] like this"))
        assertFalse(says("[Image #1] Like that [attached: /a/x.png]", "Like this"))
    }

    /** They were a question: only one that is new since they went, and only as they were typed. */
    @Test fun anOldQuestionOnACardIsNotTheAnswer() {
        fun card(state: String, vararg questions: String) = Decision(id = "d1", state = state, by = "mac", answer = "No", askedBack = questions.mapIndexed { i, q -> AskedBack(i + 1, q, answer = "Yes.") })
        assertEquals("another question, an hour ago", false, DecisionsApi.took(card("open", "Why not Green?"), "Green", setOf(1)))
        assertEquals("new, and has the word in it", false, DecisionsApi.took(card("open", "Why not Green?"), "Green", emptySet()))
        assertEquals("the Mac said no", false, DecisionsApi.took(card("answered", "Yes, but is it backed up?"), "Yes", setOf(1)))
        assertEquals("the same words, asked before", false, DecisionsApi.took(card("open", "is it backed up"), "is it backed up", setOf(1)))
        assertEquals(true, DecisionsApi.took(card("open", "Why not Green?", "is it  backed up"), "is it backed up\n", setOf(1)))
        assertEquals("answered after that", true, DecisionsApi.took(card("answered", "is it backed up"), "is it backed up", emptySet()))
        assertEquals("which are new isn't known", null, DecisionsApi.took(card("open", "is it backed up"), "is it backed up", null))
    }

    /** The words of an answer that waits for its session's turn, as the tower writes them. */
    @Test fun whatAWaitingAnswerSays() {
        fun says(answer: String, words: String) = DecisionsApi.says(WaitingAnswer(question = "q1", answer = answer), words)
        assertTrue(says("The one by the wall", "The one by the wall\n"))
        assertTrue("each on its line", says("1. Long\n2. No bark", "No bark"))
        assertTrue(says("1. Mine\n2. No bark", "Mine\n\nNo bark"))
        assertTrue("beside what was picked", says("1. Long; Round; and one more\n2. No bark", "and one more"))
        assertTrue("their own number", says("2. of May", "2. of May"))
        assertTrue(says("Two lines\nof mine", "Two lines\nof mine"))
        assertFalse("a word in it", says("1. Long\n2. No bark", "bark"))
        assertFalse("one of them only", says("1. Mine\n2. No bark", "Mine\n\nGravel"))
        assertFalse(says("Long", ""))
    }

    /** Several questions: what each was answered, whole. */
    @Test fun whatASetWasAnsweredWith() {
        val names = listOf("Beds", "Which bed?", "Paths", "What goes on the paths?")
        val set = Decision(id = "d1", state = "answered", questionId = "q1", answer = "Beds: The long one; Paths: No bark")
        fun took(answer: String, words: String) = DecisionsApi.took(set.copy(answer = answer), words, emptySet(), names)
        assertEquals(true, took(set.answer, "The long one\n\nNo bark"))
        assertEquals("one was picked", true, took(set.answer, "No bark"))
        assertEquals("one of them only", null, took(set.answer, "The long one\n\nGravel"))
        assertEquals("a word in it", null, took(set.answer, "bark"))
        assertEquals(null, took("Beds: Nothing; Paths: No bark", "No"))
        assertEquals(null, took("in its terminal: there is no need", "no"))
        assertEquals("their own colon and semicolon", true, took("Beds: Mine: no; Paths: Long; short", "Long; short"))
        assertEquals("what follows a colon of theirs is no answer", null, took("Beds: Mine: no; Paths: Long", "no"))
        // A name that begins with another's, or has one in it: the longer one counts.
        fun named(answer: String, words: String, vararg names: String) = DecisionsApi.took(set.copy(answer = answer), words, emptySet(), names.toList())
        for (n in listOf(arrayOf("Beds", "Beds: which one"), arrayOf("Beds: which one", "Beds"))) assertEquals(true, named("Beds: which one: The long one; Beds: No", "The long one", *n))
        assertEquals(true, named("Beds; Paths: Bark", "Bark", "Paths", "Beds; Paths"))
        val words = listOf("Beds", "Beds: which one", "which one", "Paths", "Beds; Paths", "one; Beds", "", "x")
        for (a in words) for (b in words) for (x in words) for (y in words) for (n in listOf(listOf(a, b), listOf(b, a), words)) named("$a: $x; $b: $y", x, *n.toTypedArray())
        assertEquals("whoever's name is on it, its words don't say who else's they are", null, DecisionsApi.took(set.copy(by = "mac"), "Gravel", emptySet(), names))
        assertEquals("one question has no name before it", true, took("The one by the wall", "The one by the wall"))
        assertEquals("by its question, without a title", true, took("Which bed?: Mine; Paths: Long", "Mine"))
        val asked = set.copy(state = "open", answer = "", askedBack = listOf(AskedBack(1, "Which is dry?\nIs bark dear?")))
        assertEquals("their fields in one question", true, DecisionsApi.took(asked, "Is bark dear?", emptySet(), names))
        assertEquals(true, DecisionsApi.took(asked, "Which is dry?\n\nIs bark dear?", emptySet(), names))
        assertEquals(false, DecisionsApi.took(asked, "bark", emptySet(), names))
    }
}
