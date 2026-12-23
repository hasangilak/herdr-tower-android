package dev.herdertower.phone.ui

import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionPr
import dev.herdertower.phone.api.Pr
import dev.herdertower.phone.api.DecisionsApi

/**
 * What the open card says on its face, the same for every kind of decision:
 * where it comes from and since when, what is asked, and what it is about.
 * Nothing here has to be decoded: no confidence, no codes, no names for kinds.
 * Those, and everything whole, are in its Details.
 */
object FaceModel {
    /** [head]: what is asked, or what a PR does. [summary]: what it is about ([code]: the command itself, as nothing says what it does). */
    data class Face(val head: String, val summary: String = "", val code: Boolean = false)

    /** "tool-library · 12 min". */
    fun line(d: Decision, now: Long, withSpace: Boolean = true): String =
        listOf(if (withSpace) d.space.trim() else "", DecisionsApi.waited(d, now)).filter { it.isNotEmpty() }.joinToString(" · ")

    fun face(d: Decision): Face {
        if (d.kind == "merge" && d.prs.isNotEmpty()) return if (d.prs.size == 1) pr(d.prs.first()) else Face("${d.prs.size} pull requests to merge")
        val head = DecisionModel.headline(d).trim()
        if (d.summary.isNotBlank()) return Face(head, d.summary.trim())
        val code = DecisionModel.verbatim(d)
        val about = (if (code) d.full.trim().ifEmpty { null } else null) ?: DecisionModel.detail(d).orEmpty()
        return Face(head, if (code) about else DescriptionModel.opening(about).ifEmpty { about }, code && about.isNotEmpty())
    }

    /**
     * How many lines the headline [head] may take. Three; but a question that
     * stands whole nowhere else on the card is shown whole: one with a
     * [warned] card, and one the tower left in its own words because it
     * merges, deploys or deletes ([Decision.asked] is empty). A much longer
     * one is whole in Details.
     */
    fun headLines(d: Decision, head: String, warned: Boolean): Int =
        if (d.kind != "merge" && head.length <= OWN_WORDS && d.asked.isNullOrBlank() && (warned || d.asked != null)) Int.MAX_VALUE else 3

    /** So long (characters) a question in its own words stays its card's title: the tower's own measure. */
    private const val OWN_WORDS = 170

    /** A PR by what it does: the first sentence of its description, then the rest; its title, cleaned, when nobody described it. */
    fun pr(p: DecisionPr): Face {
        val about = when (val a = DescriptionModel.about(p)) {
            is DescriptionModel.About.Summary -> a.text
            is DescriptionModel.About.Opening -> a.text
            else -> p.summary.trim()
        }
        if (about.isEmpty()) return Face(plainTitle(p.title).ifEmpty { "Pull request #${p.number}" })
        val (first, rest) = firstSentence(about)
        return Face(first, rest)
    }

    /** "#318 into dev": under a PR's headline. */
    fun prLine(p: DecisionPr): String = into(p.number, p.base)

    fun into(number: Long, base: String): String = "#$number" + if (base.isBlank()) "" else " into $base"

    /** The merge sheet's headline and the words under it: as its card has them ([about]), else its title in plain words. */
    fun sheet(title: String, number: Long, about: String?): Face {
        val (first, rest) = firstSentence(about.orEmpty())
        return if (first.isNotEmpty()) Face(first, rest) else Face(plainTitle(title).ifEmpty { "Pull request #$number" })
    }

    private val TICKET = Regex("""^\s*\[?[A-Z][A-Z0-9]{1,9}-\d+]?\s*[:·-]?\s*""")
    private val COMMIT = Regex("""^\s*(feat|fix|chore|refactor|docs|test|tests|perf|ci|build|style|revert|release)(\([^)]*\))?!?:\s*""", RegexOption.IGNORE_CASE)

    /** A PR's title as a sentence: without its ticket's code and without "feat(checkout):". */
    /**
     * Held back, and yet the user can do something about it on its own sheet:
     * its checks fail (theirs to judge, with the second yes) or it conflicts.
     * A draft, or one its session or a review is still on, isn't theirs yet.
     */
    fun worthALook(pr: Pr?): Boolean = pr != null && pr.open && !pr.draft && pr.review?.running != true && !PrModel.fixing(pr) &&
        (pr.checks.state == "failing" || pr.mergeable == "conflicting")

    /** Why [p] isn't in the merge, under its name: the card's own words for it ([label]) without the number that stands above, else what GitHub says of it ([pr]). */
    fun heldBack(p: DecisionPr, label: String, pr: Pr?): String {
        val into = p.base.ifBlank { "its base" }
        val why = label.substringAfter("isn't in this merge: ", "").ifBlank {
            when {
                pr?.state == "merged" -> return "Merged into $into"
                pr != null && PrModel.trouble(pr) == "behind" -> "it is behind $into"
                pr?.mergeable == "conflicting" -> "it has conflicts with $into"
                pr?.checks?.state == "failing" -> "its checks fail"
                else -> "it isn't ready"
            }
        }
        return "Not in this merge: ${why.trimEnd('.')}"
    }

    /**
     * An answer's reason in two: what the answer was called first, or what it
     * is in other words, when the tower gave it new ones ("First called: (b)":
     * its first line, never cut, on every answer), and why.
     */
    fun reason(why: String): Pair<String, String> {
        val first = why.trim().substringBefore('\n').trim()
        return if (OTHER_WORDS.any(first::startsWith)) first to why.trim().substringAfter('\n', "").trim() else "" to why.trim()
    }
    private val OTHER_WORDS = listOf("First called: ", "In other words: ")

    /** Why the tower picks it, without saying again that it does: the one filled answer is its pick. */
    fun pickWhy(why: String): String = why.trim().removePrefix("the tower's pick").removePrefix("The tower's pick").trimStart(':', '.', ',', ' ').replaceFirstChar { it.uppercase() }

    /** One that waits, in the list: what is asked; for a merge what its PR does ("Merge 2: …" what the first of two does). */
    /** The user's questions on [d] that have their answer, as the card's face shows them: the last two; its details have them all. */
    fun exchange(d: Decision): List<AskedBack> = d.askedBack.filter { it.answered }.sortedBy { it.n }.takeLast(2)

    /**
     * The tower's own line on how the card came back, as it stands: while a
     * question of the user's waits it says that (or that it reached nobody),
     * with every one of them. Null when [exchange] says it all.
     */
    fun cameBack(d: Decision): String? = if (d.news != null && d.askedBack.all { it.answered }) null else DecisionModel.againLine(d)

    /** What [cameBack] says of the answered ones already isn't shown a second time. */
    fun shownExchange(d: Decision): List<AskedBack> = if (d.askedBack.any { !it.answered } && d.againIsTheirQuestion) emptyList() else exchange(d)

    fun row(d: Decision): String =
        if (d.kind != "merge" || d.prs.isEmpty()) face(d).head
        else "Merge${if (d.prs.size > 1) " ${d.prs.size}" else ""}: ${pr(d.prs.first()).head}"

    /**
     * The most height (dp) the answers may take of a card that has [card]:
     * most of the screen's [room], but the question itself, [asked] high,
     * always stays above them. Nobody answers what they can't see. [least]:
     * what the card has when its lines (Undo, a reply) stand above it. The
     * answers never take more than fits then: a line that comes or goes takes
     * its room from the words, and no answer moves by it.
     */
    fun answersMost(card: Float, room: Float, asked: Float, big: Boolean, least: Float = card): Float {
        val share = room * if (big) 0.5f else 0.72f
        val card = card.coerceAtMost(least)
        // The card's own edge and the question; a very long one in large letters scrolls.
        val question = (asked + 14f).coerceAtMost(card * 0.62f)
        return share.coerceAtMost(card - question).coerceAtLeast(56f)
    }

    /** A reply on one line: its first line in plain words, with the next one when it only says "Yes." */
    fun replyLine(reply: String): String {
        val lines = ChatModel.shots(reply).first.lines().map(DescriptionModel::plain).filter { it.isNotBlank() }
        val first = lines.firstOrNull() ?: return "Sent a picture"
        return if (first.length < 12 && lines.size > 1) "$first ${lines[1]}" else first
    }

    fun plainTitle(raw: String): String {
        val t = raw.trim().replaceFirst(TICKET, "").replaceFirst(COMMIT, "").replaceFirst(TICKET, "").trim()
        return t.ifEmpty { raw.trim() }.replaceFirstChar { it.uppercase() }
    }

    private val END = Regex("""[.!?](?=\s+["“(]?[A-Z0-9])""")

    /** The first sentence of [s] (without its full stop) and what follows. */
    fun firstSentence(s: String): Pair<String, String> {
        val at = END.find(s)?.range?.first ?: return s.trim().removeSuffix(".") to ""
        return s.take(at + 1).trim().removeSuffix(".") to s.drop(at + 1).trim()
    }

    /** Why it is the user's, in a sentence: "It came to you because high risk always does." */
    fun why(d: Decision): String? {
        val decided = d.scores?.takeIf { it.decided == "escalate" }?.decidedWhy?.trim()?.trimEnd('.').orEmpty()
        return when {
            decided.isNotEmpty() -> "It came to you because $decided."
            // A name for its kind says nothing ("a choice"); a reason does ("it reads production data").
            d.why.isNotBlank() && d.why.trim().lowercase() !in KINDS -> sentence(d.why)
            else -> null
        }
    }

    /** "High risk: it reads production data." */
    fun risk(d: Decision): String? {
        val s = d.scores ?: return null
        val why = s.riskWhy.trim().trimEnd('.')
        return "${s.risk.replaceFirstChar { it.uppercase() }} risk" + if (why.isEmpty()) "." else ": $why."
    }

    /** Each answer with what the tower says for it, whole, in the order they stand: the face has the pick's alone, and may cut it. */
    fun reasons(d: Decision): List<Pair<String, String>> =
        DecisionModel.answerOrder(d).mapNotNull { d.options.getOrNull(it) }.filter { it.why.isNotBlank() }.map { it.label.trim() to it.why.trim() }

    /** "shop, docs and api": who asks. */
    fun who(d: Decision): String? = d.sessions.map { it.label }.filter { it.isNotBlank() }.distinct().takeIf { it.isNotEmpty() }?.let { names ->
        if (names.size == 1) names.first() else names.dropLast(1).joinToString(", ") + " and " + names.last()
    }

    private val KINDS = setOf("a choice", "choice", "question", "a question", "merge", "waiting", "permission", "raised", "blocked", "failed")

    private fun sentence(s: String) = s.trim().trimEnd('.').replaceFirstChar { it.uppercase() } + "."

    /** What stands under the merge button of a PR: "Checks pass", else what the tower notes of it. */
    fun checks(p: DecisionPr): String = DecisionModel.checks(p)?.first?.replaceFirstChar { it.uppercase() }.orEmpty()

    /** A PR that breaks something for others, in a line; what and where is in its Details. */
    /** " into dev", when all of [prs] go there. */
    fun oneBase(prs: List<DecisionPr>): String = prs.map { it.base.trim() }.distinct().singleOrNull()?.takeIf { it.isNotEmpty() }?.let { " into $it" }.orEmpty()

    /**
     * Under the button that merges several: what must be known before it is
     * tapped, and stays in view with it however far the list above scrolls:
     * which of them break something, and where each goes when not all go to one branch.
     */
    fun mergeWhy(prs: List<DecisionPr>): String {
        fun names(l: List<DecisionPr>) = l.map { "#${it.number}" }.let { if (it.size < 2) it.joinToString() else it.dropLast(1).joinToString(", ") + " and " + it.last() }
        val breaking = prs.filter { p -> p.impact?.let { ImpactModel.breaking(it) }.orEmpty().isNotEmpty() }
        val runs = prs.fold(emptyList<List<DecisionPr>>()) { all, p -> if (all.lastOrNull()?.last()?.base == p.base) all.dropLast(1) + listOf(all.last() + p) else all + listOf(listOf(p)) }
        return listOfNotNull(
            if (breaking.isEmpty()) null else "${names(breaking)} break${if (breaking.size == 1) "s" else ""} something other code uses.",
            // All to one branch: the button has its name.
            if (runs.size < 2) names(prs) + "." else runs.joinToString(", then ") { names(it) + " into " + it.first().base.ifBlank { "its base" } } + ".",
            "In this order, after you confirm.",
        ).joinToString(" ")
    }

    /**
     * What makes answering [d] dangerous, above its answers, where it doesn't
     * scroll away with the words: "High risk: it deletes rows in the live
     * database.", or that its one PR breaks something ([impact]: the tower
     * looks for that). Several PRs have it on their button ([mergeWhy]).
     */
    fun warning(d: Decision, impact: Boolean = true): String? = when {
        d.kind != "merge" -> if (d.scores?.high == true) risk(d) else null
        d.prs.size == 1 && impact -> d.prs.first().impact?.let(ImpactModel::breaking)?.takeIf { it.isNotEmpty() }?.let { breaks(it.size) }
        else -> null
    }

    /** The whole text of [d], when its [face] doesn't say all of it (the tower's own summary has its full message by its side already); else null. */
    fun more(d: Decision, face: Face): String? {
        if (d.kind == "merge" || d.summary.isNotBlank()) return null
        val all = d.full.trim().ifEmpty { DecisionModel.detail(d).orEmpty() }
        fun bare(s: String) = s.filter(Char::isLetterOrDigit)
        return all.takeIf { it.isNotEmpty() && bare(it) != bare(face.summary) }
    }

    /** A planned check of the PR's that failed, by what it shows (not its code): on the face, never only in Details. Null when none did. */
    fun failedCheck(v: dev.herdertower.phone.api.PrValidation?): String? {
        val failed = v?.checks.orEmpty().filter { it.status == "failed" }
        val first = failed.firstOrNull() ?: return null
        val what = first.what.trim().ifEmpty { "see Details" }
        return if (failed.size == 1) "A planned check failed: $what" else "${failed.size} planned checks failed: $what, and ${failed.size - 1} more"
    }

    fun breaks(n: Int): String = if (n == 1) "Breaks something other code uses" else "Breaks $n things other code uses"

    /** Over an empty queue that wasn't read in this connection. */
    const val CANT_TELL = "Can't tell right now"

    /** "3 need you", "1 needs you", "Nothing needs you": the queue's title says it itself. */
    fun title(open: Int): String = if (open == 0) "Nothing needs you" else "$open need${if (open == 1) "s" else ""} you"
}
