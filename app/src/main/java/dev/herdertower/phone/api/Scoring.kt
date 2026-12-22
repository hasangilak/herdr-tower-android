package dev.herdertower.phone.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A question's risk and confidence (a tower with `scoring`, herder-tower's
 * `crate::scoring`): [risk] `low`, `medium` or `high` and why; the tower's own
 * [floor]; [confidence] 0 to 1 (the brain's, moved by the user's answers) and
 * why; what they [decided] (`auto` or `escalate`) and why; the [kind] the
 * user's answers are learned by; and the card's [line].
 */
@Serializable
data class Scores(
    /** Not said: never taken for "low", which lets a notification answer it. */
    val risk: String = "medium",
    @SerialName("risk_why") val riskWhy: String = "",
    val floor: String = "",
    @SerialName("floor_why") val floorWhy: String = "",
    val confidence: Double = 0.0,
    @SerialName("confidence_why") val confidenceWhy: String = "",
    /** The brain's own (null: it gave none, and its word decided). */
    @SerialName("brain_confidence") val brainConfidence: Double? = null,
    val decided: String = "",
    @SerialName("decided_why") val decidedWhy: String = "",
    val kind: String = "",
    val line: String = "",
) {
    val high: Boolean get() = risk == "high"
}

/** One thing the tower answered for the user (`GET /v1/answered`): [text] is the line the history keeps. */
@Serializable
data class AnsweredRow(val at: Long = 0, val session: String? = null, val name: String? = null, val space: String? = null, val text: String = "")

/** The confidence a question needs to be answered for the user: from [low] for low risk, [medium] for medium; [learn]: the user's answers move it. */
@Serializable
data class ScoringThresholds(val low: Double = 0.6, val medium: Double = 0.85, val learn: Boolean = true)

@Serializable
data class AnsweredResponse(
    val answered: List<AnsweredRow> = emptyList(),
    val scoring: ScoringThresholds = ScoringThresholds(),
    /** `balanced`, `fewer`, `careful`, or null (set by hand). */
    val preset: String? = null,
)

/** An answered-for-you line, read apart: what was asked, what was answered, why, and its scores. */
data class AnsweredParts(
    val question: String,
    val answer: String,
    val because: String,
    val risk: String?,
    val confidence: Double?,
    val riskWhy: String,
)

object ScoringApi {
    /**
     * A card's scores, as the Mac's scores_text: "Risk medium (it reaches a
     * remote service) · confidence 0.62 · yours: …"; the confidence only when
     * the brain gave one, and why it came to the user when that says more.
     */
    fun text(s: Scores): String = buildString {
        append("Risk ${s.risk}")
        s.riskWhy.trim().takeIf { it.isNotEmpty() }?.let { append(" ($it)") }
        if (s.brainConfidence != null) append(" · confidence ${"%.2f".format(java.util.Locale.ROOT, s.confidence)}")
        val decided = s.decidedWhy.trim()
        if (s.decided == "escalate" && decided.isNotEmpty() && decided != s.riskWhy.trim()) append(" · yours: $decided")
    }

    /** Why the confidence is what it is ("the brain said 0.75; you chose its pick 3 of 3 times for this kind"), when the tower says. */
    fun confidenceLine(s: Scores): String? = s.confidenceWhy.trim().takeIf { it.isNotEmpty() && s.brainConfidence != null }?.let { "Confidence: $it" }

    /**
     * Reads "answered for you: <question> -> <answer>, because <why> (risk low ·
     * confidence 0.82; risk: <why>)" apart; a line from before scores has no
     * scores, a line it can't read is all question.
     */
    fun parseAnswered(text: String): AnsweredParts {
        var rest = text.trim().removePrefix("answered for you:").trim()
        var risk: String? = null
        var confidence: Double? = null
        var riskWhy = ""
        val at = rest.lastIndexOf(" (risk ")
        if (at >= 0 && rest.endsWith(")")) {
            val scored = rest.substring(at + 2, rest.length - 1)
            risk = Regex("""^risk (low|medium|high)""").find(scored)?.groupValues?.get(1)
            confidence = Regex("""confidence ([0-9]+(?:\.[0-9]+)?)""").find(scored)?.groupValues?.get(1)?.toDoubleOrNull()
            riskWhy = scored.substringAfter("; risk: ", "").trim()
            if (risk != null) rest = rest.substring(0, at).trim()
        }
        val arrow = rest.indexOf(" -> ")
        val because = rest.indexOf(", because ", startIndex = maxOf(arrow, 0))
        val asked = if (arrow >= 0) rest.substring(0, arrow) else rest.substringBefore(", because ")
        val answer = when {
            arrow < 0 -> ""
            because > arrow -> rest.substring(arrow + 4, because)
            else -> rest.substring(arrow + 4)
        }
        val why = if (because >= 0) rest.substring(because + ", because ".length) else ""
        return AnsweredParts(asked.trim(), answer.trim(), why.trim(), risk, confidence, riskWhy)
    }

    /** "risk low · confidence 0.82", or "" for a line from before scores. */
    fun badge(p: AnsweredParts): String = listOfNotNull(
        p.risk?.let { "risk $it" },
        p.confidence?.let { "confidence ${"%.2f".format(java.util.Locale.ROOT, it)}" },
    ).joinToString(" · ")

    /** The record's line for it: "Which database? → Postgres, because it's what the repo uses · risk low · confidence 0.82". */
    fun recordLine(text: String): String {
        val p = parseAnswered(text)
        val head = if (p.answer.isNotEmpty()) "${p.question} → ${p.answer}" else p.question
        return listOf(head + (if (p.because.isNotEmpty()) ", because ${p.because}" else ""), badge(p)).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /** How the tower decides, as the Mac's settings say it. */
    fun thresholdsLine(t: ScoringThresholds): String =
        "Low risk is answered for you from confidence ${"%.2f".format(java.util.Locale.ROOT, t.low)}, medium from ${"%.2f".format(java.util.Locale.ROOT, t.medium)}; " +
            "high risk, and anything on the escalate list (deploys, pushes, merges, deletes, secrets, infrastructure, money), always comes to you." +
            " Your answers on cards ${if (t.learn) "move" else "don't move"} the confidence for that kind of question."
}
