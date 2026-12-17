package dev.herdertower.phone.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Risk and confidence (herder-tower's scoring): read off the tower, and said as the Mac's card says it. */
class ScoringTest {
    private val scored = """{"risk":"medium","risk_why":"it reaches a remote service","floor":"low","floor_why":"",""" +
        """"confidence":0.62,"confidence_why":"the brain said 0.70; you chose another 1 of 3 times","brain_confidence":0.7,""" +
        """"decided":"escalate","decided_why":"medium risk needs confidence 0.85","kind":"isa|bash:curl","line":"risk medium · confidence 0.62"}"""

    @Test fun aDecisionAndAQuestionCarryTheirScores() {
        val d = TowerJson.decodeFromString(Decision.serializer(), """{"id":"d1","kind":"permission","title":"Allow curl?","scores":$scored}""")
        assertEquals("medium", d.scores?.risk)
        assertEquals(0.62, d.scores!!.confidence, 1e-9)
        assertEquals("escalate", d.scores!!.decided)
        val q = TowerJson.decodeFromString(Question.serializer(), """{"id":"q1","session":"t3","kind":"claude-permission","scores":$scored}""")
        assertEquals("isa|bash:curl", q.scores?.kind)
        // A tower from before scoring: none.
        assertNull(TowerJson.decodeFromString(Decision.serializer(), """{"id":"d2"}""").scores)
        // A decision made here from an older tower's question set carries the set's.
        assertEquals("medium", DecisionsApi.ofQuestion(q.copy(decision = "escalate"), "isa").scores?.risk)
    }

    @Test fun aCardSaysItsScoresAsTheMacDoes() {
        val s = TowerJson.decodeFromString(Scores.serializer(), scored)
        assertEquals("Risk medium (it reaches a remote service) · confidence 0.62 · yours: medium risk needs confidence 0.85", ScoringApi.text(s))
        // The brain gave no confidence: none said. Answered for the user: no "yours".
        assertEquals("Risk low (stays in its project)", ScoringApi.text(Scores(risk = "low", riskWhy = "stays in its project", confidence = 0.9, decided = "auto", decidedWhy = "low risk")))
        // Why it came to the user, only when it says more than the risk's why.
        assertEquals("Risk high (it deploys) · confidence 0.90", ScoringApi.text(Scores(risk = "high", riskWhy = "it deploys", confidence = 0.9, brainConfidence = 0.9, decided = "escalate", decidedWhy = "it deploys")))
        assertTrue(Scores(risk = "high").high)
        assertFalse(s.high)
        assertEquals("Confidence: the brain said 0.70; you chose another 1 of 3 times", ScoringApi.confidenceLine(s))
    }

    @Test fun anAnsweredForYouLineIsReadApart() {
        val p = ScoringApi.parseAnswered(
            "answered for you: Which package manager? -> pnpm, because the repo has a pnpm-lock.yaml (risk low · confidence 0.82; risk: stays in its project and can be undone)",
        )
        assertEquals("Which package manager?", p.question)
        assertEquals("pnpm", p.answer)
        assertEquals("the repo has a pnpm-lock.yaml", p.because)
        assertEquals("low", p.risk)
        assertEquals(0.82, p.confidence!!, 1e-9)
        assertEquals("stays in its project and can be undone", p.riskWhy)
        assertEquals("risk low · confidence 0.82", ScoringApi.badge(p))
        assertEquals(
            "Which package manager? → pnpm, because the repo has a pnpm-lock.yaml · risk low · confidence 0.82",
            ScoringApi.recordLine("answered for you: Which package manager? -> pnpm, because the repo has a pnpm-lock.yaml (risk low · confidence 0.82; risk: stays in its project)"),
        )
        // A line from before scores: no badge; a swapped answer keeps its note; a line it can't read is all question.
        val old = ScoringApi.parseAnswered("answered for you: Where to start? -> Start with the small fix, because it's routine")
        assertEquals("Start with the small fix" to null, old.answer to old.risk)
        assertEquals("", ScoringApi.badge(old))
        assertEquals("Yes (not \"Yes, and don't ask again\")", ScoringApi.parseAnswered("answered for you: Allow? -> Yes (not \"Yes, and don't ask again\"), because it's routine").answer)
        assertEquals("Start with the small fix.", ScoringApi.parseAnswered("Start with the small fix.").question)
    }

    @Test fun answeredAndItsThresholdsAreReadOffTheTower() {
        val r = TowerJson.decodeFromString(
            AnsweredResponse.serializer(),
            """{"answered":[{"at":5,"session":"t3","name":"api","space":"isa","text":"answered for you: A? -> B, because C"}],"scoring":{"low":0.6,"medium":0.85,"learn":true},"preset":"balanced"}""",
        )
        assertEquals("api", r.answered.single().name)
        assertEquals("balanced", r.preset)
        assertEquals(
            "Low risk is answered for you from confidence 0.60, medium from 0.85; high risk, and anything on the escalate list (deploys, pushes, merges, deletes, secrets, infrastructure, money), always comes to you. Your answers on cards move the confidence for that kind of question.",
            ScoringApi.thresholdsLine(r.scoring),
        )
        assertTrue(ScoringApi.thresholdsLine(r.scoring.copy(learn = false)).endsWith("don't move the confidence for that kind of question."))
        assertTrue(TowerJson.decodeFromString(StreamHello.serializer(), """{"features":["scoring"]}""").scoring)
    }
}
