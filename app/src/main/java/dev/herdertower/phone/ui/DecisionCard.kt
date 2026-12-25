package dev.herdertower.phone.ui

import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionPr
import dev.herdertower.phone.api.DecisionsApi
import dev.herdertower.phone.api.Pr
import dev.herdertower.phone.api.PrsApi
import dev.herdertower.phone.data.DecisionOver
import dev.herdertower.phone.data.TowerSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** What a decision's card says, in words (the card and the tests read these). */
object DecisionModel {
    /**
     * A merge's PR that isn't in its merge: a draft, conflicts, checks that
     * fail (the tower's `merge` gate, as the Mac's card leaves it out). Its
     * answer is shown as not included, with why, and is never a merge button.
     */
    fun leftOut(d: Decision, i: Int, known: Map<String, Pr> = emptyMap()): Boolean {
        if (d.kind != "merge") return false
        val p = d.prs.getOrNull(i) ?: return false
        return p.merge?.let { it.blocked != null || it.needsOverride != null } == true ||
            d.options.getOrNull(i)?.label?.contains("isn't in this merge") == true ||
            known[p.key]?.let { !PrModel.readyForUser(it) } == true
    }

    /** It is merged: the card shows so until the tower takes it away (or while the card's other PRs wait). */
    fun merged(d: Decision, i: Int, known: Map<String, Pr>): Boolean = d.prs.getOrNull(i)?.let { known[it.key]?.state } == "merged"

    /**
     * A left-out PR's answer, in words: the tower's own ("#840 isn't in this
     * merge: it's a draft"), or what the phone knows of it now (its session
     * fixing it, its review still running, a draft).
     */
    fun leftOutLabel(d: Decision, i: Int, known: Map<String, Pr> = emptyMap()): String {
        val label = d.options.getOrNull(i)?.label.orEmpty()
        val p = d.prs.getOrNull(i) ?: return label
        if (merged(d, i, known)) return "Merged #${p.number}" + if (p.base.isBlank()) "" else " into ${p.base}"
        if (label.contains("isn't in this merge")) return label
        val pr = known[p.key]
        val why = when {
            // First, as in the tower's own gate: a closed draft is closed.
            pr?.state == "closed" -> "it's closed"
            pr != null && PrModel.fixing(pr) -> PrModel.fixLine(pr)?.removeSuffix(".")?.replaceFirstChar { it.lowercase() } ?: "its session is fixing it"
            pr?.draft == true -> "it's a draft"
            pr?.review?.running == true -> "its review still runs"
            pr?.mergeable == "conflicting" || p.merge?.blocked?.contains("conflict") == true -> "it has conflicts with ${p.base.ifBlank { "its base" }}"
            p.merge?.blocked != null -> midSentence(p.merge.blocked)
            pr?.checks?.state == "failing" -> "its checks fail"
            p.merge?.needsOverride != null -> midSentence(p.merge.needsOverride)
            // Never a grey "Merge PR #841" with nothing that says why.
            else -> "it isn't ready yet"
        }
        return "#${p.number} isn't in this merge: $why"
    }

    private fun midSentence(s: String): String = s.trim().trimEnd('.').let { if (it.startsWith("GitHub")) it else it.replaceFirstChar { c -> c.lowercase() } }

    /**
     * Option [i] as its button says it. The line under a PR that isn't in the
     * merge stays while it explains the tower's own reason ("2 checks
     * failing: end-to-end"); it goes when the phone knows better by now
     * (merged, or held back since), where it would say the opposite.
     */
    fun shown(d: Decision, i: Int, known: Map<String, Pr>): dev.herdertower.phone.api.DecisionOption = d.options[i].let {
        if (leftOut(d, i, known) && (merged(d, i, known) || "isn't in this merge" !in it.label)) it.copy(why = "") else it
    }

    /** The PRs a merge card merges, in order: those not left out. */
    fun goes(d: Decision, known: Map<String, Pr> = emptyMap()): List<DecisionPr> =
        if (d.kind != "merge") emptyList() else d.prs.filterIndexed { i, _ -> !leftOut(d, i, known) }

    /**
     * What a merge card's one button merges, named so it can't be misread (as
     * the tower's `merge_what`): "#839 and #842", "all 4" (every PR of the
     * card, three or more), "5 of 7" (too many to name). Never "both".
     */
    fun mergeWhat(numbers: List<Long>, total: Int): String = when {
        numbers.size == total && total >= 3 -> "all $total"
        numbers.size <= 4 -> numbers.map { "#$it" }.let { if (it.size < 2) it.joinToString() else it.dropLast(1).joinToString(", ") + " and " + it.last() }
        else -> "${numbers.size} of $total"
    }

    /** The button that merges every PR going in, in order ("Merge #839 and #842"), or null when one or none goes. */
    fun mergeAllLabel(d: Decision, known: Map<String, Pr> = emptyMap()): String? =
        goes(d, known).takeIf { it.size >= 2 }?.let { "Merge " + mergeWhat(it.map { p -> p.number }, d.prs.size) }

    /** Under it: "In order: #839 into dev, then #842 into dev." */
    fun mergeAllWhy(d: Decision, known: Map<String, Pr> = emptyMap()): String =
        "In order: " + goes(d, known).joinToString(", then ") { "#${it.number} into ${it.base.ifBlank { "its base" }}" } + ". Each shows what it does before it merges."

    /** The PRs a merge leaves out, said in the confirmation: "#840 isn't in this merge: it's a draft." */
    fun leftOutLines(d: Decision, known: Map<String, Pr> = emptyMap()): List<String> =
        d.prs.indices.filter { leftOut(d, it, known) }.map { leftOutLabel(d, it, known).trimEnd('.') + "." }

    /** The sheet's line for the [i]th of [all]: "1 of 2 in this merge: #839, then #842". */
    fun chainNote(all: List<DecisionPr>, i: Int): String =
        "${i + 1} of ${all.size} in this merge: " + all.joinToString(", then ") { "#${it.number}" }

    /** "Back from hold: PR #829 merged, which it waited for", on a card that came back; null otherwise. */
    fun backLine(d: Decision): String? = d.fromHold?.takeIf { d.hold == null }?.why?.trim()?.takeIf { it.isNotEmpty() }?.let { "Back from hold: $it" }

    /**
     * The same card asked again (the same id, minutes after it closed): the
     * tower's words and when, "Asked again: you answered “10% first” at
     * 20:37". Null when it wasn't, or when it is back from hold (that line
     * shows instead, as on the Mac).
     */
    fun againLine(d: Decision, clock: (Long) -> String = { dayClock(it) }): String? {
        if (backLine(d) != null) return null
        val a = d.again ?: return null
        val why = a.why.trim().trimEnd('.').takeIf { it.isNotEmpty() } ?: return null
        return if (a.atMs > 0) "$why at ${clock(a.atMs)}" else why
    }

    /** The amber line above a card: back from hold, else asked again. */
    fun topLine(d: Decision, clock: (Long) -> String = { dayClock(it) }): String? = backLine(d) ?: againLine(d, clock)

    /** The same in a list's row: only that it came back, from hold or since its answer never arrived. */
    fun rowBack(d: Decision, clock: (Long) -> String = { dayClock(it) }): String? = if (d.back != null) topLine(d, clock) else null

    /** An On hold card's lines: the user's words in quotes (none: nothing), and who held it and since when ("Held by you, on a phone, since 14:20"). */
    fun holdReason(d: Decision): String? = if (d.heldByTower) null else d.hold?.reason?.trim()?.takeIf { it.isNotEmpty() }?.let { "“$it”" }

    /** Held by the tower (a merge raise): it waits for its PR's merge card, where the merge is asked. */
    const val TOWER_HOLD = "Waiting for its merge card"

    fun holdLine(d: Decision): String {
        val h = d.hold ?: return "On hold"
        if (d.heldByTower) return TOWER_HOLD
        val since = if (h.sinceMs > 0) " since ${clock(h.sinceMs)}" else ""
        val waits = h.untilPrs.takeIf { it.isNotEmpty() }?.joinToString(", ") { "#" + it.substringAfter('#') }?.let { " · back when $it merges" }.orEmpty()
        return "Held by ${DecisionsApi.heldBy(h.by)}$since$waits"
    }

    /** "On hold · 2". */
    fun holdLabel(n: Int): String = "On hold · $n"

    /** Whether "Back to waiting" is offered: a hold the user (or another screen) made; never the tower's own, which ends with its merge card. */
    fun unholdable(d: Decision): Boolean = d.held && !d.heldByTower

    /** Whether it can be put on hold from here: open, the tower's own (not one made here). */
    fun holdable(d: Decision): Boolean = d.open && !d.legacy && d.hold == null

    /** "3 sessions wait · 2 min". */
    fun stakeLine(d: Decision, now: Long): String = listOf(DecisionsApi.stake(d), DecisionsApi.waited(d, now)).filter { it.isNotBlank() }.joinToString(" · ")

    /**
     * A waiting row's second line: "sandbox · asked 3× · 3 sessions wait ·
     * 2 min". Under its space's header the space is left out ([withSpace]).
     */
    fun rowLine(d: Decision, now: Long, withSpace: Boolean = true): String =
        listOf(if (withSpace) d.space else "", if (d.count > 1) "asked ${d.count}×" else "", DecisionsApi.stake(d).lowercase(), DecisionsApi.waited(d, now))
            .filter { it.isNotBlank() }.joinToString(" · ")

    /**
     * The waiting cards by space, in the queue's order within each and the
     * spaces in the order their first card comes: grouped only when they are
     * from more than one space (else one group, no header: the first is "").
     */
    fun bySpace(list: List<Decision>): List<Pair<String, List<Decision>>> {
        val groups = list.groupBy { it.space.trim() }.toList()
        return if (groups.size > 1) groups else listOf("" to list)
    }

    /** A space's header over its cards: "sandbox", or "No space" for those outside every space. */
    fun spaceHead(space: String): String = space.ifBlank { "No space" }

    /**
     * The order a card's answers show in, as indexes into its options: the
     * tower's pick first, the rest as given. A merge keeps its order (one
     * answer per PR, in the order to merge them).
     */
    fun answerOrder(d: Decision): List<Int> = DecisionsApi.answerOrder(d)

    /** How many answers show as full-width buttons; the rest are smaller, beside each other. */
    const val BIG_ANSWERS = 2

    /**
     * The answers that show smaller, beside each other, without a line under
     * them. None when one of them was called something else first ("First
     * called: (c)"): that stands on every answer, or nobody knows which of
     * them the session's own "(c)" is. Nor when one sends more than it says.
     */
    fun smallAnswers(d: Decision): List<Int> {
        val rest = answerOrder(d).drop(BIG_ANSWERS)
        return if (d.kind == "merge" || !answerable(d) || rest.any { FaceModel.reason(d.options[it].why).first.isNotEmpty() || SendsModel.line(d, it) != null }) emptyList() else rest
    }

    /** A PR's checks in the card's words (the tower's own when it gives them) and whether they're bad news. */
    fun checks(pr: DecisionPr): Pair<String, PrModel.Tone>? {
        val tone = when (pr.checks) {
            "pass" -> PrModel.Tone.Good
            "pending" -> PrModel.Tone.Pending
            "fail" -> PrModel.Tone.Bad
            else -> return pr.note.takeIf { it.isNotBlank() }?.let { it to PrModel.Tone.Pending }
        }
        val word = pr.note.takeIf { it.isNotBlank() } ?: when (tone) {
            PrModel.Tone.Good -> "checks pass"
            PrModel.Tone.Bad -> "checks fail"
            else -> "checks running"
        }
        return word to tone
    }

    /** The question as the card's headline: never one cut short ("…"), which is shown as it was asked; unless that stands right under it already ([Decision.asked]). */
    fun headline(d: Decision): String = if (d.title.endsWith("…") && d.asked.isNullOrBlank()) d.titleFull?.takeIf { it.isNotBlank() } ?: d.title else d.title

    /** Its text is a command or a plan the user approves: shown word for word, not as prose (a command only on request, once the tower says what it does: `summary`). */
    fun verbatim(d: Decision): Boolean = d.kind == "permission" || d.kind == "blocked" || dev.herdertower.phone.api.PlansApi.isRevisionCard(d)

    /**
     * What the card has and doesn't show: the question as it was asked
     * (when the headline is shorter) and the whole message; for a command
     * the tower told in words, the command itself; or null. A tower without
     * `summary` sends neither.
     */
    fun unshown(d: Decision): String? {
        if (d.summary.isBlank()) return null
        if (verbatim(d)) return d.full.trim().ifEmpty { null }
        val asked = d.titleFull?.trim().orEmpty().takeIf { it.isNotEmpty() && it != headline(d).trim() && it !in d.summary }
        return listOfNotNull(asked, d.full.trim().ifEmpty { null }).joinToString("\n\n").ifEmpty { null }
    }

    /** What the box under the title shows: what the detail says beyond the title (a question's whole text often starts with it), or null. */
    fun detail(d: Decision): String? {
        val full = d.detail.trim()
        val title = d.title.trim().removeSuffix("…").trimEnd()
        val rest = if (title.isNotEmpty() && full.startsWith(title)) full.removePrefix(title).trim() else full
        return rest.takeIf { it.isNotBlank() }
    }

    fun answerable(d: Decision): Boolean = DecisionsApi.answerable(d)

    /** A merge card the user can ask more of, in words, for its PRs: the tower's own (not made here), open, with PRs. */
    fun takesPrWords(d: Decision): Boolean = d.kind == "merge" && !d.legacy && d.open && d.prs.isNotEmpty()

    /** The field under the Merge button. */
    const val PR_WORDS_HINT = "Want something more in this PR? Type it here…"

    /**
     * What a merge card says of a note sent: "You asked: also rename the
     * filter", then which PR when the card has several and it was for some
     * ("for #987"), and when ("14:20").
     */
    fun noteLine(d: Decision, n: dev.herdertower.phone.api.PrNote, clock: (Long) -> String = { dayClock(it) }): String {
        val some = n.prs.takeIf { d.prs.size > 1 && it.isNotEmpty() && it.size < d.prs.size }
        val tail = listOfNotNull(
            some?.joinToString(" and ", prefix = "for ") { "#" + it.substringAfterLast('#') },
            n.atMs.takeIf { it > 0 }?.let(clock),
        )
        return "You asked: ${n.text.trim()}" + if (tail.isEmpty()) "" else " · " + tail.joinToString(" · ")
    }

    /** The snack once it went: "Sent to its session: …" (several: "to 2 sessions"). */
    fun noteSent(r: dev.herdertower.phone.api.DecisionAnswered): String =
        if (r.reading) "Being read first. A question gets its answer here on the card, a change goes to the session that wrote it."
        else if (r.to.size > 1) "Sent to ${r.to.size} sessions. The card stays here for the merge." else "Sent to its session. The card stays here for the merge."

    /**
     * What a card without answers to tap offers instead: the stepper for a
     * question set, the user's own words for one that takes them, Show on
     * Mac for a session blocked on what the tower can't read (and for a kind
     * the app doesn't know, when it names a session), nothing for PRs merged
     * one by one.
     */
    enum class Fallback { Questions, Words, Show, None }

    /**
     * A card the tower couldn't read (`blocked`, or a kind the app doesn't
     * know) whose session has a question set open now: its dialog, read
     * since. Its options are the card's answers, as on the Mac; Show on Mac
     * stays only as the way out.
     */
    fun blockedSet(d: Decision, questions: List<dev.herdertower.phone.api.Question>): dev.herdertower.phone.api.Question? {
        if (answerable(d)) return null
        val here = d.sessions.map { it.address }.filter { it.isNotBlank() }.toSet()
        return questions.filter { it.session in here && it.status in setOf("open", "failed") && it.tabs.isNotEmpty() }.maxByOrNull { it.atMs }
    }

    /** A blocked card's answers from its session's question set: the tower's recommendations, else a short menu's own options. */
    fun blockedOptions(q: dev.herdertower.phone.api.Question): List<dev.herdertower.phone.api.DecisionOption> = blockedCard(q).options

    /** The same as a card of its own: with what each answer sends ([Decision.sends]). */
    fun blockedCard(q: dev.herdertower.phone.api.Question): Decision = DecisionsApi.ofQuestion(q, "")

    fun fallback(d: Decision): Fallback = when {
        !answerable(d) -> if (d.sessions.any { it.address.isNotBlank() }) Fallback.Show else Fallback.None
        d.options.isNotEmpty() -> Fallback.None
        d.questionId != null -> Fallback.Questions
        d.kind == "merge" -> Fallback.None
        else -> Fallback.Words
    }

    /** "Show on Mac", or with several sessions "Show mediaroom on Mac". */
    fun showLabel(d: Decision, s: dev.herdertower.phone.api.DecisionSession): String =
        if (d.sessions.size > 1) "Show ${s.label} on Mac" else "Show on Mac"

    /** Whether "Other answer" is offered beside the answers: for what a person could answer in words. */
    fun takesWords(d: Decision): Boolean = d.options.isNotEmpty() && d.kind in setOf("question", "choice", "raised", "failed")

    /** The queue's line under its title: "3 need you", or null, and "2 working". */
    fun status(open: Int, working: Int, reach: Boolean, current: Boolean = reach): Pair<String?, String> {
        val need = if (open > 0) "$open need${if (open == 1) "s" else ""} you" else null
        val rest = buildList {
            // Said only of a queue that was read in this connection: an old one may have got a card since.
            if (need == null) add(if (current) FaceModel.title(0) else FaceModel.CANT_TELL)
            if (working > 0) add("$working working")
            if (!reach) add("Mac out of reach")
        }.joinToString(" · ")
        return need to rest
    }

    /**
     * Which open decision is the one shown open, and its tag: the picked one,
     * else the one [showing] already, else the first. The tower sorts its
     * queue again all the time: a card doesn't change for another one while
     * it is read, or under the thumb that is about to answer it.
     */
    fun focus(open: List<Decision>, picked: String?, showing: String? = null): Pair<Decision?, String> {
        val first = open.firstOrNull()
        val f = open.firstOrNull { it.id == picked } ?: open.firstOrNull { it.id == showing } ?: first
        return f to if (f != null && f.id == picked && f.id != first?.id) "Picked" else "Next"
    }

    /**
     * [list] in the order it is on screen already ([before], by id), what is
     * new at the end: where every card is open one below another, none
     * changes its place under the thumb when the tower sorts them again.
     */
    fun steady(list: List<Decision>, before: List<String>): List<Decision> {
        val at = before.withIndex().associate { (i, id) -> id to i }
        return list.sortedBy { at[it.id] ?: Int.MAX_VALUE }
    }

    /**
     * The card the user [picked] stays theirs until another one took its place
     * ([stood] there before, [now] it is another, or none): when it comes back
     * later (it was answered and asks something, say), it doesn't push the
     * one that is open then out of its place.
     */
    fun stillPicked(picked: String?, stood: String?, now: String?): String? = if (picked != null && stood == picked && now != picked) null else picked

    /** What became of the last answer given here. */
    enum class Went { Reading, Asked, OnItsWay, In, Failed }

    /**
     * Where the answer [a] is now, by the queue's [list]: the tower takes an
     * answered decision off it, keeps one whose answer it is still typing
     * into the session, and opens it again when that failed.
     */
    fun went(a: TowerSession.AnsweredHere, list: List<Decision>): Went = if (a.asked) Went.Asked else if (a.lost) Went.Failed
    // (Its card can be on hold meanwhile, and off the queue: that doesn't make it answered.)
    else if (a.reading) Went.Reading else when (list.firstOrNull { it.id == a.decision.id }?.state) {
        "answering" -> Went.OnItsWay
        "open", DecisionsApi.SENDING -> Went.Failed
        else -> Went.In
    }

    /** "Answered: Allow once", "On its way: Allow once", "Didn't go in: Allow once". */
    fun wentLine(a: TowerSession.AnsweredHere, went: Went): String {
        val words = a.answer.trim().replace(Regex("""\s+"""), " ")
        val head = when (went) { Went.Reading -> "Reading"; Went.Asked -> "Asked"; Went.OnItsWay -> "On its way"; Went.In -> "Answered"; Went.Failed -> "Didn't go in" }
        return if (words.isEmpty()) head else "$head: $words"
    }

    /** [before], and why; the tower's own "Not sent: …" is the whole sentence already, and so is that nobody knows. */
    fun said(before: String, why: String): String = if (why.startsWith("Not sent") || why == TowerSession.UNSURE) why else "$before: $why"

    /** What became of words for a merge card's PRs that failed with [e]. */
    fun notAsked(e: Throwable): String = when {
        e is DecisionOver -> e.message.orEmpty()
        TowerSession.neverWentIn(e) -> "Couldn't send it: ${TowerSession.describe(e)}"
        else -> TowerSession.UNSURE_ASKED
    }

    /** Why an answer didn't go in, on its card. */
    fun notIn(why: String): String = said("It didn't go in", why)

    /** Why an answer can't be tapped now. */
    const val OLD = "Not connected: this card may be old. You can answer once your queue has been read again."
}

/**
 * What the screens that show decisions share: sending an answer, answering
 * in one's own words, dismissing, and merging: a merge is never answered
 * through its decision, but through its PR's own two steps (the sheet shows
 * what merging would do, and asks a second time when checks fail).
 */
class DecisionHost(private val session: TowerSession, private val scope: CoroutineScope, private val snack: (String) -> Unit) {
    var words by mutableStateOf<Decision?>(null)
    /** The words of [words] were sent and taken back. */
    private var undone = false
    fun wordsBack(d: Decision) { undone = true; words = d }
    var merging by mutableStateOf<Pr?>(null)
    /** What that PR does, in a sentence or two, as its card says it. */
    private var about by mutableStateOf<String?>(null)
    /** A merge of several, in order, while its sheet steps through them: the PRs and which one is up. */
    var chain by mutableStateOf<Pair<List<DecisionPr>, Int>?>(null)

    /** The PRs as the phone knows them now (what a merge card's rows say beyond the decision). */
    val prs get() = session.prs
    val resolveOn get() = session.resolveSupported

    /** The tower's state: its running "Merge all" chains. */
    val state get() = session.state

    /** Whether the tower runs a card's "Merge all" itself when the phone asks. */
    val chainOn get() = session.mergeChainSupported

    /** A "Merge all" waiting for the user's yes: the card and its PRs, in order. */
    var confirmingAll by mutableStateOf<Pair<Decision, List<DecisionPr>>?>(null)

    /**
     * Merge all: with a tower that takes it, the whole chain is handed to the
     * tower after one yes (it waits for GitHub between them and has a PR that
     * fell behind fixed by its session); else each PR's own look-then-merge,
     * in order, from here.
     */
    /** False, with why, while the queue on screen is an old one: nothing is answered from it. */
    private fun canAnswer(): Boolean = session.current().also { if (!it) tell(DecisionModel.OLD) }

    /** Said inside the dialog the user types in: the app's own line would stand behind it. */
    private var said by mutableStateOf<String?>(null)
    /** Connected again: what was said of an old card is over. */
    @Composable
    private fun OldNoMore() {
        val current by session.queueCurrent.collectAsStateWithLifecycle()
        LaunchedEffect(current) { if (current && said == DecisionModel.OLD) said = null }
    }
    private fun tell(text: String) {
        if (words != null || asking != null || holding != null) said = text else snack(text)
    }

    /** False, with why, when the card of [d] asks something else by now: what goes by its id alone would meet a question nobody has read. */
    private fun stillAsks(d: Decision, not: String): Boolean {
        val now = session.decisions.value.firstOrNull { it.id == d.id } ?: return true
        return TypedFor.asksSame(d, now).also { if (!it) tell("$not: this has changed meanwhile. Look again.") }
    }

    fun mergeAllTapped(d: Decision, list: List<DecisionPr>) {
        if (!canAnswer()) return
        if (chainOn.value) confirmingAll = d to list else mergeAll(list)
    }

    private fun handOver(d: Decision, list: List<DecisionPr>, shownMs: Long) {
        if (!canAnswer()) return
        scope.launch {
            session.mergeAll(d, list.map { it.key }, shownMs)
                .onSuccess { snack("The tower merges ${DecisionModel.mergeWhat(list.map { it.number }, list.size)} in order.") }
                .onFailure { e ->
                    snack(
                        if (e is dev.herdertower.phone.api.TowerApiException && e.code == "running") "The tower is merging these already."
                        else DecisionModel.said("Couldn't hand the merge to the tower", TowerSession.describe(e)),
                    )
                }
        }
    }

    /** "Stop merging": nothing more of the chain is merged. */
    fun stopChain(id: String) {
        scope.launch {
            session.stopMerges(id).onSuccess { snack("Stopped: nothing more is merged.") }.onFailure { snack("Couldn't stop it: ${TowerSession.describe(it)}") }
        }
    }

    /** The question sets blocked sessions have open now (a blocked card answers with its session's). */
    val questions get() = session.questions

    /** The answer of the blocked card [d], from its session's question set: typed into the dialog by the tower. */
    fun answerSet(d: Decision, q: dev.herdertower.phone.api.Question, label: String, shownMs: Long) {
        if (q.status == "answering" || !canAnswer()) return
        val choice = DecisionsApi.legacyChoice(q, label) ?: return snack("The question changed: open it to answer.")
        if (undoMs > 0) {
            feel(Feel.Taken)
            session.answerSoon(d, null, label, undoMs, TowerSession.SetAnswer(q, listOf(dev.herdertower.phone.api.TabAnswer(0, choice))), shownMs)
            return
        }
        scope.launch {
            session.answerQuestion(q.id, listOf(dev.herdertower.phone.api.TabAnswer(0, choice)), shownMs)
                .onSuccess { snack("Answered: $label") }
                .onFailure { snack(DecisionModel.said("Couldn't answer", TowerSession.why(it))) }
        }
    }

    /** Every PR the card merges, in order: each one's own look and merge, the next opening once one merged. */
    fun mergeAll(list: List<DecisionPr>) {
        if (list.isEmpty()) return
        chain = list to 0
        merge(list.first())
    }

    private fun mergedOne() {
        val (list, i) = chain ?: return run { merging = null }
        val next = list.getOrNull(i + 1)
        if (next == null) {
            chain = null
            merging = null
            if (list.size > 1) snack("Merged ${DecisionModel.mergeWhat(list.map { it.number }, list.size)}.")
        } else {
            chain = list to i + 1
            merge(next)
        }
    }
    /** The answer tapped last, by its card: the button that shows it's on its way. */
    var sent by mutableStateOf<Pair<String, Int>?>(null)
        private set

    /** The merge card whose "Ask for a change" is being typed. */
    var asking by mutableStateOf<Decision?>(null)

    /** The decision whose Hold asks for the user's reason now. */
    var holding by mutableStateOf<Decision?>(null)

    /** On hold, with the user's words: off the queue and every count until it changes. */
    fun hold(d: Decision, reason: String, done: (Boolean) -> Unit = {}) {
        if (!canAnswer() || !stillAsks(d, "Not put on hold")) return done(false)
        scope.launch {
            session.holdDecision(d, reason)
                .onSuccess { snack("On hold: it's off your queue until it changes."); done(true) }
                .onFailure { tell(if (it is DecisionOver) it.message.orEmpty() else "Couldn't hold it: ${TowerSession.describe(it)}"); done(false) }
        }
    }

    /** "Back to waiting": in the queue again, counted. */
    fun unhold(d: Decision) {
        scope.launch {
            session.unholdDecision(d)
                .onSuccess { snack("Back on your queue.") }
                .onFailure { snack(if (it is DecisionOver) it.message.orEmpty() else "Couldn't take it off hold: ${TowerSession.describe(it)}") }
        }
    }

    /** "Resolve conflicts" asked from a card, by PR: being asked, asked, or why it couldn't be. */
    val resolves = androidx.compose.runtime.mutableStateMapOf<String, ResolveStep>()

    /** Asks the PR's session to resolve its conflicts, or to bring it up to date: never to merge. */
    fun resolve(d: Decision, pr: Pr) {
        val ref = pr.ref ?: return
        if (!canAnswer()) return
        if (resolves[pr.id] is ResolveStep.Asking || session.prs.value[pr.id]?.let(PrsApi::fixing) == true) return
        resolves[pr.id] = ResolveStep.Asking
        feel(Feel.Taken)
        scope.launch {
            session.resolveConflicts(ref, dev.herdertower.phone.api.DecisionsApi.sendsOf(d, pr.id)?.text)
                .onSuccess { r ->
                    // The PR itself says who is on it now, and for how long: conflicts that come back later can be asked for again.
                    if ((r.fix ?: r.pr?.fix) != null) resolves.remove(pr.id) else resolves[pr.id] = ResolveStep.Asked(PrModel.resolvedLine(r, pr))
                }
                .onFailure {
                    resolves[pr.id] = ResolveStep.Failed(PrModel.resolveFailed(it))
                    feel(Feel.Wrong)
                    snack(PrModel.resolveFailed(it))
                }
        }
    }

    /** How long an answer can be taken back before it goes to the tower; 0: it goes at once (the screens as they were). */
    var undoMs = 0L

    /** An answer went in, or was taken: what the hand feels. */
    var feel: (Feel) -> Unit = {}

    /** [shownMs]: how long the answer had stood where it was pressed. */
    fun answer(d: Decision, index: Int, shownMs: Long) {
        if (d.sending || session.taken(d.id) || !canAnswer()) return
        if (undoMs > 0 && d.kind != "merge") {
            feel(Feel.Taken)
            session.answerSoon(d, index, d.options.getOrNull(index)?.label ?: return, undoMs, shownMs = shownMs)
            return
        }
        sent = d.id to index
        if (d.kind == "merge") {
            // One option per PR, in the order to merge them.
            d.prs.getOrNull(index)?.let(::merge) ?: snack("That pull request isn't there any more.")
            return
        }
        scope.launch { session.answerTapped(d, index, shownMs).onFailure { if (TowerSession.neverWentIn(it)) failed(it, d) } }
    }

    /** More for a merge card's PRs (all, or [pr] alone): the card stays open; [done] says whether it went (the field clears then). */
    fun askMore(d: Decision, text: String, pr: String?, done: (Boolean) -> Unit) {
        if (!canAnswer()) return done(false)
        scope.launch {
            session.askMoreOnPrs(d, text, pr)
                .onSuccess { snack(DecisionModel.noteSent(it)); done(true) }
                .onFailure { tell(DecisionModel.notAsked(it)); done(false) }
        }
    }

    /** What is typed for a merge card's sessions and hasn't gone yet: the same words in its field and in the dialog. */
    fun asked(id: String): String = session.typedElse["ask:$id"].orEmpty()
    fun keepAsked(id: String, text: String) = session.typedElse.keep("ask:$id", text)

    /** The user's own words; whether they went on their way (else the field keeps them). */
    fun sendWords(d: Decision, text: String, shownMs: Long): Boolean {
        if (!canAnswer() || !stillAsks(d, "Not sent")) return false
        sent = null
        if (undoMs > 0) {
            feel(Feel.Taken)
            session.answerSoon(d, null, text, undoMs, shownMs = shownMs)
            return true
        }
        // (Not known yet whether they are in: the card says so, or their own line once it is gone. A bar would still say it when they are.)
        scope.launch { session.answerWords(d, text, shownMs).onFailure { if (TowerSession.neverWentIn(it)) failed(it, d) } }
        return true
    }

    /** Brings a session to the front in Herdr on the Mac: where a `blocked` decision is answered. */
    fun show(s: dev.herdertower.phone.api.DecisionSession) = showInHerdr(session, s.address, s.label, snack)

    private fun failed(e: Throwable, d: Decision) {
        // Its card says why, where the answer was tapped: not twice.
        if (e !is DecisionOver && session.decisions.value.any { it.id == d.id && it.error != null }) return
        snack(if (e is DecisionOver) e.message.orEmpty() else DecisionModel.said("Couldn't answer", TowerSession.why(e)))
    }

    /** Answers being taken back now, by their card (or question). */
    var takingBack by mutableStateOf(emptySet<String>())
        private set

    /**
     * Takes an answer back that the tower has and that isn't in yet. Its card
     * opens when that is quick ([onBack]); later the user may be at another
     * one, which stays: then a line says where it is.
     */
    fun takeBack(w: dev.herdertower.phone.api.WaitingAnswer, onBack: (String) -> Unit) {
        if (w.target in takingBack) return
        takingBack = takingBack + w.target
        val from = android.os.SystemClock.uptimeMillis()
        scope.launch {
            session.takeBack(w).onSuccess { r ->
                feel(Feel.Back)
                val partly = AnswerLineModel.back(r) { a -> r.decision?.sessions?.firstOrNull { it.address == a }?.label ?: a }
                if (r.decision?.held == false && android.os.SystemClock.uptimeMillis() - from < 1_000) onBack(r.decision.id)
                else if (partly == null) snack(if (r.decision?.held == true) "Taken back. Its card is on hold." else "Taken back. Its card waits in your queue again.")
                partly?.let(snack)
            }.onFailure { snack(AnswerLineModel.notBack(it)) }
            takingBack = takingBack - w.target
        }
    }

    fun dismiss(d: Decision) {
        if (!canAnswer() || !stillAsks(d, "Not dismissed")) return
        scope.launch { session.dismissDecision(d).onSuccess { snack("Dismissed.") }.onFailure { snack(TowerSession.describe(it)) } }
    }

    /** A PR's own Merge: the sheet that looks first, then merges. */
    fun merge(pr: DecisionPr) {
        about = pr.summary.trim().ifEmpty { null }
        merging = session.prs.value[pr.key] ?: Pr(key = pr.key, repo = pr.repo, number = pr.number, base = pr.base, title = pr.title, url = pr.url.orEmpty(), merge = pr.merge ?: dev.herdertower.phone.api.PrGate(can = true))
    }

    @Composable
    fun Dialogs() {
        OldNoMore()
        words?.let { d ->
            CoversCards()
            // Not sent, taken back or refused: the words are there again.
            var text by remember(d.id) { mutableStateOf(session.typedAnswers[d.id].orEmpty()) }
            val queue by session.decisions.collectAsStateWithLifecycle()
            // (Opened by Undo when its card is over already: it has left the queue, though this dialog never saw it there.)
            val typed = remember(d.id) { TypedFor(d, android.os.SystemClock.uptimeMillis(), listed = undone && session.stands(d.id) == null) }
            val ask = remember(typed, queue) { typed.look(queue.firstOrNull { it.id == d.id }, android.os.SystemClock.uptimeMillis()) }
            // A press refused since the question changed: the notice says that nothing went.
            var refused by remember(ask) { mutableStateOf(false) }
            var copied by remember(ask) { mutableStateOf(false) }
            // A changed question is read before it is answered, a long one too.
            val read = remember(ask) { ReadThrough() }
            val scroll = rememberScrollState()
            LaunchedEffect(ask) { said = null }
            val context = LocalContext.current
            fun close() { words = null; undone = false; said = null }
            WordsDialog(
                "Your answer", onClose = ::close,
                // No card is left to open it from again: only Cancel gives the words up.
                beside = { if (!ask.gone || copied || text.isBlank()) close() }, scroll = scroll,
                confirm = {
                    val unread = ask.sends && ask.changed && read.doneAt == null
                    val large = LocalDensity.current.fontScale > 1.3f
                    TextButton(enabled = text.isNotBlank(), onClick = {
                        val at = android.os.SystemClock.uptimeMillis()
                        when {
                            // (It stands where Send stood: a press meant for that must not scroll the question's start away.)
                            unread && at - ask.since < STILL_MS -> refused = true
                            unread -> {
                                refused = true
                                scope.launch { read.more(scroll) }
                            }
                            !ask.counts(at, read.doneAt) -> if (ask.changed || ask.gone) refused = true else said = JUST_HERE
                            ask.gone -> {
                                copyWords(context, text)
                                copied = true
                                session.unsentDone(d.id)
                            }
                            // Its card shows what changed; the words are there again when the field is opened from it.
                            !ask.sends -> close()
                            // What is typed answers the question in view: it was there since then.
                            sendWords(ask.shown, text.trim(), at - ask.since) -> close()
                        }
                    }) { Text(if (ask.gone) "Copy" else if (unread) showRest(read, large) else if (!ask.sends) "See the card" else "Send") }
                },
            ) {
                // The notice and what is asked now come into view together, also where the dialog has to scroll.
                val notice = remember(typed) { androidx.compose.foundation.relocation.BringIntoViewRequester() }
                LaunchedEffect(ask) {
                    if (ask.gone || ask.changed) notice.fromItsTop()
                }
                Column(Modifier.bringIntoViewRequester(notice), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (ask.gone || ask.changed) InDialog(TypedFor.notice(ask, refused, copied))
                    Text(ask.question, Modifier.readThrough(read), style = MaterialTheme.typography.bodyMedium, color = if (ask.changed) tc.text else tc.muted, fontWeight = if (ask.changed) FontWeight.SemiBold else null)
                }
                OutlinedTextField(text, { text = it; said = null; copied = false; session.typedAnswers.keep(d.id, it) }, Modifier.fillMaxWidth(), minLines = 2, maxLines = 6, placeholder = { Text("Say what should happen") })
                said?.let { InDialog(it) }
            }
        }
        merging?.let { p ->
            val prs by session.prs.collectAsStateWithLifecycle()
            val c = chain
            SaysAbove(PrModel.mergePrint(prs[p.id] ?: p)) {
                MergeSheet(
                    session, prs[p.id] ?: p, about = about,
                    onDismiss = { merging = null; chain = null },
                    chain = c?.let { (list, i) -> DecisionModel.chainNote(list, i) },
                    onMerged = if (c != null) ({ mergedOne() }) else null,
                )
            }
        }
        confirmingAll?.let { (d, list) ->
            CoversCards()
            // More PRs than fit: nothing merges before the last one was in view.
            val all = rememberScrollState()
            var seenAt by remember(d.id, list) { mutableStateOf<Long?>(null) }
            LaunchedEffect(all.maxValue, all.value) { if (seenAt == null && all.maxValue != Int.MAX_VALUE && !all.canScrollForward) seenAt = android.os.SystemClock.uptimeMillis() }
            SaysAbove(d.id to list) {
                AlertDialog(
                    onDismissRequest = { confirmingAll = null },
                    title = { Text("Merge ${DecisionModel.mergeWhat(list.map { it.number }, list.size)} in order?") },
                    text = {
                        // Every PR of a long list can be read before it is confirmed.
                        Column {
                            Column(Modifier.weight(1f, fill = false).verticalScroll(all), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                list.forEachIndexed { i, p -> Text("${i + 1}. #${p.number} into ${p.base.ifBlank { "its base" }}" + (p.title.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    p.impact?.let(ImpactModel::breaking)?.takeIf { it.isNotEmpty() }?.let { Text(FaceModel.breaks(it.size), style = MaterialTheme.typography.bodySmall, color = tc.failed) }
                                }
                                DecisionModel.leftOutLines(d).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = tc.muted) }
                                Text("The tower merges them one after the other, each once the one before landed. One that falls behind or conflicts is fixed by its session first; only what can't be fixed comes back to you.", style = MaterialTheme.typography.bodySmall, color = tc.faint)
                            }
                            NotSentAbove()
                        }
                    },
                    confirmButton = {
                        // The word on the button changes under the thumb: a tap meant for the one before doesn't merge.
                        val still = rememberStill(seenAt == null)
                        val merge = still.tap {
                            handOver(d, list, it)
                            confirmingAll = null
                        }
                        TextButton(modifier = Modifier.still(still), onClick = {
                            if (seenAt == null) scope.launch { all.animateScrollTo(all.value + all.viewportSize * 3 / 4) } else merge()
                        }) { Text(if (seenAt == null) "Show the rest ↓" else "Merge in order") }
                    },
                    dismissButton = { TextButton(onClick = { confirmingAll = null }) { Text("Cancel") } },
                )
            }
        }
        asking?.let { d ->
            CoversCards()
            var text by remember(d.id) { mutableStateOf(asked(d.id)) }
            var going by remember(d.id) { mutableStateOf(false) }
            // Which PR, when the card has several; null: all of them.
            var which by remember(d.id) { mutableStateOf<String?>(null) }
            WordsDialog(
                "Ask for a change", onClose = { asking = null; said = null },
                confirm = {
                    TextButton(enabled = text.isNotBlank() && !going, onClick = {
                        going = true
                        said = null
                        askMore(d, text.trim(), which) { ok -> going = false; if (ok) { keepAsked(d.id, ""); if (asking?.id == d.id) asking = null } }
                    }) { Text(if (going) "Sending…" else "Send") }
                },
            ) {
                Text(if (d.prs.size > 1 && which == null) "It goes to the sessions that wrote them. The card stays here for the merge." else "It goes to the session that wrote it. The card stays here for the merge.", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
                if (d.prs.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Toggle("All ${d.prs.size}", on = which == null) { which = null }
                    d.prs.forEach { p -> Toggle("#${p.number}", on = which == p.key) { which = p.key } }
                }
                OutlinedTextField(text, { text = it; said = null; keepAsked(d.id, it) }, Modifier.fillMaxWidth(), minLines = 2, maxLines = 6, placeholder = { Text("What should be different?") })
                said?.let { InDialog(it) }
            }
        }
        holding?.let { d ->
            CoversCards()
            var reason by remember(d.id) { mutableStateOf(session.typedElse["hold:" + d.id].orEmpty()) }
            var going by remember(d.id) { mutableStateOf(false) }
            WordsDialog(
                "Put it on hold", onClose = { holding = null; said = null },
                confirm = {
                    TextButton(enabled = !going, onClick = {
                        going = true
                        said = null
                        hold(d, reason.trim()) { ok -> going = false; if (ok) { session.typedElse.remove("hold:" + d.id); if (holding?.id == d.id) holding = null } }
                    }) { Text("Hold") }
                },
            ) {
                Text(d.title, style = MaterialTheme.typography.bodyMedium, color = tc.muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text("It stays open, off your queue and uncounted, and comes back by itself when it changes.", style = MaterialTheme.typography.bodySmall, color = tc.faint)
                OutlinedTextField(reason, { reason = it; said = null; session.typedElse.keep("hold:" + d.id, it) }, Modifier.fillMaxWidth(), minLines = 1, maxLines = 4, placeholder = { Text("What it waits for (optional)") })
                said?.let { InDialog(it) }
            }
        }
    }
}

/** Words typed so far, kept until they went in: an empty field keeps none. */
private fun MutableMap<String, String>.keep(key: String, text: String) { if (text.isBlank()) remove(key) else put(key, text) }

/** Puts the user's own words on the clipboard. */
internal fun copyWords(context: android.content.Context, words: String) {
    context.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText("Your answer", words.trim()))
}

/** Brings its first line into view, however long it is, and comes back once the screen shows that. */
internal suspend fun androidx.compose.foundation.relocation.BringIntoViewRequester.fromItsTop() {
    // (What changed is laid out first.)
    repeat(2) { withFrameNanos { } }
    bringIntoView(androidx.compose.ui.geometry.Rect(0f, 0f, 1f, 1f))
    repeat(2) { withFrameNanos { } }
}

/** A line of the app's inside a dialog the user types in, read aloud when it comes. */
@Composable
internal fun InDialog(text: String) = Text(
    text, Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tc.decisionInk.copy(alpha = 0.12f)).padding(horizontal = 12.dp, vertical = 8.dp)
        .semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite },
    style = MaterialTheme.typography.bodyMedium, color = tc.text,
)

@Composable
fun rememberDecisionHost(session: TowerSession): DecisionHost {
    val scope = rememberCoroutineScope()
    val snack = LocalSnack.current
    return remember(session) { DecisionHost(session, scope, snack) }
}

/**
 * A decision, open: where it comes from and why it's the user's, what waits
 * on it and for how long, the decision in a sentence, and its answers as
 * large buttons, the tower's own pick first in amber.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DecisionCard(
    d: Decision,
    now: Long,
    host: DecisionHost,
    onQuestion: (String) -> Unit,
    onSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** "Next" for the head of the queue, "Picked" for one opened from further down. */
    tag: String? = null,
    showSpace: Boolean = true,
) {
    val known by host.prs.collectAsStateWithLifecycle()
    val sets by host.questions.collectAsStateWithLifecycle()
    val steady = rememberSteady(d, DecisionModel.blockedSet(d, sets))
    val asks = SteadyModel.asks(steady.shown, known, steady.set?.id)
    CompositionLocalProvider(LocalAsks provides asks) { CardOf(steady, now, host, onQuestion, onSession, modifier, tag, showSpace) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardOf(
    steady: Steady,
    now: Long,
    host: DecisionHost,
    onQuestion: (String) -> Unit,
    onSession: (String) -> Unit,
    modifier: Modifier,
    tag: String?,
    showSpace: Boolean,
) {
    val d = steady.shown
    val context = LocalContext.current
    val snack = LocalSnack.current
    // What sends something goes only while the card still says what is so.
    fun sends(label: String? = null, act: (Long) -> Unit): (Long) -> Unit = { ms -> if (steady.takes(label)) act(ms) else snack(SteadyModel.notSent(steady.news).substringBefore('\n')) }
    var menu by remember { mutableStateOf(false) }
    val known by host.prs.collectAsStateWithLifecycle()
    // Its "Merge all" the tower runs, if any: each PR's place in it, and Stop.
    val towerState by host.state.collectAsStateWithLifecycle()
    val chain = if (d.kind == "merge") remember(towerState?.merges, d.id) { dev.herdertower.phone.api.MergesApi.of(dev.herdertower.phone.api.MergesApi.parse(towerState?.merges), d.id) } else null
    // A blocked session whose dialog the tower has read since: answered here, with its own options.
    val blocked = steady.set
    Card(modifier, strong = true) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Back from hold, or asked again: in amber, above the rest.
            DecisionModel.topLine(d)?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium, color = tc.decisionInk, fontWeight = FontWeight.Medium) }
            Row(verticalAlignment = Alignment.Top) {
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    if (tag != null) Text(
                        tag, Modifier.clip(CircleShape).background(tc.talk).padding(horizontal = 8.dp, vertical = 1.dp),
                        style = MaterialTheme.typography.labelSmall, color = tc.onTalk, fontWeight = FontWeight.Bold,
                    )
                    if (showSpace && d.space.isNotBlank()) Text(d.space, style = MaterialTheme.typography.labelLarge, color = tc.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (d.why.isNotBlank()) Tag(d.why)
                    Text(DecisionModel.stakeLine(d, now), style = MaterialTheme.typography.labelMedium, color = tc.muted)
                }
                Box {
                    Box(
                        Modifier.size(36.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "More for this decision") { menu = true }
                            .semantics { contentDescription = "More for this decision" },
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.MoreVert, null, Modifier.size(20.dp), tint = tc.muted) }
                    DropdownMenu(menu, { menu = false }) {
                        CoversCards()
                        d.sessions.forEach { s ->
                            DropdownMenuItem(text = { Text("Open ${s.label}") }, onClick = { menu = false; onSession(s.address) })
                        }
                        d.questionId?.let { q -> DropdownMenuItem(text = { Text("Every option") }, onClick = { menu = false; onQuestion(q) }) }
                        if (perPr(d)) d.prs.forEach { pr ->
                            DropdownMenuItem(text = { Text("Open #${pr.number} on GitHub") }, onClick = {
                                menu = false
                                if (!openPr(context, Pr(repo = pr.repo, number = pr.number, url = pr.url.orEmpty()))) snack("No link for this pull request.")
                            })
                        }
                        if (DecisionModel.holdable(d)) DropdownMenuItem(text = { Text("Put on hold…") }, onClick = { menu = false; host.holding = d })
                        if (d.open && !(d.legacy && d.kind == "merge")) DropdownMenuItem(text = { Text("Dismiss: it isn't mine") }, onClick = { menu = false; host.dismiss(d) })
                    }
                }
            }
            // The tower's short title, whole; one it had to cut is shown as it was asked, smaller when that takes lines.
            val head = DecisionModel.headline(d)
            Text(head, Modifier.semantics { heading() }, style = if (head.length > 120) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge, color = tc.text, fontWeight = FontWeight.SemiBold)
            // What it is about, in a sentence or two: whole, right under the question; all of it on request.
            if (d.summary.isNotBlank()) Text(d.summary.trim(), style = MaterialTheme.typography.bodyLarge, color = tc.text)
            DecisionModel.unshown(d)?.let { if (DecisionModel.verbatim(d)) ReadMore(d.id, "Show the command", it, code = true) else ReadMore(d.id, "Full message", it) }
            // Its risk and confidence, as the Mac's card says them (amber when the risk is high).
            d.scores?.let { ScoresLine(it) }
            // A plan, or a command nothing is said of yet, word for word (a plan's revision shows its diff whole; anything else in a box that
            // scrolls), and what an older tower sends of a message.
            val whole = dev.herdertower.phone.api.PlansApi.isRevisionCard(d)
            if (d.summary.isBlank()) (d.full.takeIf { it.isNotBlank() && DecisionModel.verbatim(d) } ?: DecisionModel.detail(d))?.let { detail -> DetailBox(d.id, detail, whole, prose = !DecisionModel.verbatim(d)) }
            // A merge with an answer per PR says it all in its answers; its links are in the menu.
            if (d.prs.isNotEmpty() && !perPr(d)) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                d.prs.forEach { pr ->
                    PrRow(pr, merge = if (d.legacy && d.open) ({ host.merge(pr) }) else null) {
                        if (!openPr(context, Pr(repo = pr.repo, number = pr.number, url = pr.url.orEmpty()))) snack("No link for this pull request.")
                    }
                }
            }
            if (d.sessions.size > 1 || (d.sessions.size == 1 && (!showSpace || DecisionModel.fallback(d) == DecisionModel.Fallback.Show))) Text(
                "Waiting: " + d.sessions.joinToString(", ") { if (showSpace) it.label else dev.herdertower.phone.api.ActsApi.inSpace(it.label, d.space) },
                style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            // In the card's own ink: the red alone can't be read on the copper.
            d.error?.let {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(tc.code).border(1.dp, tc.failed, RoundedCornerShape(14.dp)).padding(horizontal = 12.dp, vertical = 10.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                    Icon(Icons.Filled.ErrorOutline, null, Modifier.size(20.dp), tint = tc.codeText)
                    Spacer(Modifier.width(10.dp))
                    Text(DecisionModel.notIn(it), style = MaterialTheme.typography.bodyMedium, color = tc.codeText, fontWeight = FontWeight.Medium)
                }
            }
            when {
                d.state == "answering" -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = tc.decisionInk)
                    Spacer(Modifier.width(12.dp))
                    Text("Carrying out your answer…", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
                }
                !d.open && !d.sending -> DoneLine(d)
                chain?.running == true -> ChainBox(chain, onStop = { host.stopChain(chain.id) })
                else -> Sending(d.sending, inButton = host.sent?.first == d.id) { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // An old card (no connection, or the queue not read yet): its answers show and can't be tapped.
                    val current = LocalCurrent.current
                    // Sending: the answer tapped turns, the others step back.
                    fun going(i: Int) = d.sending && host.sent == d.id to i
                    fun back(i: Int? = null) = if (d.sending && (i == null || !going(i))) Modifier.alpha(0.35f) else Modifier
                    // A chain that ended (merged, stopped, or one handed back): what it did, above the answers left.
                    chain?.let { ChainBox(it, onStop = null) }
                    // Several go in: one button names exactly those, merged in order (each still shows what it does first).
                    val all = if (perPr(d) && !d.legacy) DecisionModel.mergeAllLabel(d, known) else null
                    if (all != null) BigAnswer(all, primary = true, why = DecisionModel.mergeAllWhy(d, known), enabled = current, onClick = sends { host.mergeAllTapped(d, DecisionModel.goes(d, known)) })
                    SendsRow(d, SendsModel.toRead(d, set = blocked))
                    // The tower's pick first; the first two full width, the rest smaller beside each other (a merge: one per PR, in order).
                    val order = DecisionModel.answerOrder(d)
                    val small = DecisionModel.smallAnswers(d)
                    if (DecisionModel.answerable(d)) order.filter { it !in small }.forEach { i -> val o = DecisionModel.shown(d, i, known)
                        // Left out of the merge: its words say so ("#840 isn't in this merge: it's a draft"), not a button.
                        val out = DecisionModel.leftOut(d, i, known)
                        // A merge's PR, as the Mac's row: its title and what it does, a breaking change (rose), its review score
                        // (amber: needs review; cyan: low risk; not when the break is its only reason), its planned checks, or that
                        // nothing outside depends on it. Above its button, all on the card's own edge: read, then decide.
                        if (d.kind == "merge") d.prs.getOrNull(i)?.let { p ->
                            if (i != order.first() || all != null) HorizontalDivider(Modifier.padding(vertical = 4.dp), color = tc.edge)
                            PrAbout(p, titled = true)
                            BreakingBox(p.impact)
                            if (scoreShown(p.score, p.impact)) PrModel.scoreShort(p.score)?.let { (line, needs) -> ScoreLine(line, needs) }
                            ValidationLine(p.validation)
                            QuietImpactLine(p.impact)
                        }
                        val label = if (out) DecisionModel.leftOutLabel(d, i, known) else if (all != null) d.prs.getOrNull(i)?.let { "Merge only #${it.number} into ${it.base.ifBlank { "its base" }}" } ?: o.label else o.label
                        BigAnswer(label, primary = o.pick && !out && all == null, back(i), why = o.why, sends = if (d.kind == "merge") "" else SendsModel.line(d, i).orEmpty(), enabled = !out && current, busy = going(i), onClick = sends(o.label.takeIf { d.kind != "merge" }) { host.answer(d, i, it) })
                    }
                    if (small.isNotEmpty()) FlowRow(if (small.any(::going)) Modifier else back(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        small.forEach { i ->
                            val still = rememberStill(d.options[i].label, current)
                            PillButton(d.options[i].label, Modifier.still(still), enabled = current, whole = true, onClick = still.tap(sends(d.options[i].label) { host.answer(d, i, it) }))
                        }
                    }
                    // Under the Merge button: more for its PRs, in the user's words, and what was asked already.
                    if (DecisionModel.takesPrWords(d)) PrWords(d, host)
                    if (blocked != null) {
                        val its = DecisionModel.blockedCard(blocked)
                        if (its.options.isNotEmpty() && blocked.tabs.size == 1) its.options.forEachIndexed { i, o -> BigAnswer(o.label, primary = o.pick, why = o.why, sends = SendsModel.line(its, i).orEmpty(), enabled = current, onClick = sends(o.label) { host.answerSet(d, steady.liveSet ?: blocked, o.label, it) }) }
                        else BigAnswer(if (blocked.tabs.size > 1) "Answer the ${blocked.tabs.size} questions" else "Answer", primary = true) { onQuestion(blocked.id) }
                        d.sessions.firstOrNull { it.address == blocked.session }?.let { s ->
                            TextButton(onClick = { host.show(s) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(DecisionModel.showLabel(d, s), color = tc.muted) }
                        }
                    } else when (DecisionModel.fallback(d)) {
                        DecisionModel.Fallback.Questions -> BigAnswer(if (d.why.endsWith("questions")) "Answer the ${d.why}" else "Answer", primary = true) { d.questionId?.let(onQuestion) }
                        DecisionModel.Fallback.Words -> BigAnswer("Answer in my words", primary = true) { host.words = d }
                        DecisionModel.Fallback.Show -> d.sessions.filter { it.address.isNotBlank() }.forEachIndexed { i, s ->
                            BigAnswer(DecisionModel.showLabel(d, s), primary = i == 0, why = if (d.kind == "blocked" && i == 0) "It's answered in the session itself" else "") { host.show(s) }
                        }
                        DecisionModel.Fallback.None -> {}
                    }
                    if (DecisionModel.takesWords(d)) TextButton(onClick = { if (d.questionId != null) onQuestion(d.questionId) else host.words = d }, modifier = back().heightIn(min = 48.dp)) {
                        Text("Other answer", color = tc.muted)
                    }
                    // Under the answers: it moves none of them.
                    if (steady.more) TextButton(onClick = steady.showAll, modifier = Modifier.heightIn(min = 48.dp)) { Text(
                        when {
                            steady.news == SteadyModel.News.Changed -> "This card has changed. Show it"
                            steady.answer -> "Your question is answered. Show it"
                            steady.news == SteadyModel.News.Answers -> "There are new answers now. Show them"
                            else -> "There is more on this card now. Show it"
                        }, color = tc.text,
                    ) }
                } }
            }
        }
    }
}

/**
 * More for a merge card's PRs: what was asked already ("You asked: …"), a
 * field, which PR when the card has several (all by default), and Send. It
 * goes to the PR's session as a change to make; the card stays for the merge.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrWords(d: Decision, host: DecisionHost) {
    var text by remember(d.id) { mutableStateOf(host.asked(d.id)) }
    var pick by remember(d.id) { mutableStateOf<String?>(null) }
    var sending by remember(d.id) { mutableStateOf(false) }
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        d.notes.forEach { n ->
            Text(DecisionModel.noteLine(d, n), style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        OutlinedTextField(
            text, { text = it; host.keepAsked(d.id, it) }, Modifier.fillMaxWidth(), enabled = !sending, minLines = 1, maxLines = 6,
            placeholder = { Text(DecisionModel.PR_WORDS_HINT, color = tc.faint) },
            colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(focusedTextColor = tc.text, unfocusedTextColor = tc.text, focusedBorderColor = tc.accent, unfocusedBorderColor = tc.edge, cursorColor = tc.accent),
            shape = RoundedCornerShape(18.dp),
        )
        if (d.prs.size > 1 && text.isNotBlank()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Toggle("All ${d.prs.size}", on = pick == null) { pick = null }
            d.prs.forEach { p -> Toggle("#${p.number}", on = pick == p.key) { pick = p.key } }
        }
        if (text.isNotBlank() || sending) Row(verticalAlignment = Alignment.CenterVertically) {
            PillButton(if (sending) "Sending…" else if (d.prs.size > 1 && pick == null) "Send to their sessions" else "Send to its session", enabled = !sending && text.isNotBlank()) {
                sending = true
                host.askMore(d, text, pick) { ok ->
                    sending = false
                    if (ok) { text = ""; host.keepAsked(d.id, ""); pick = null }
                }
            }
        }
    }
}

/** A space's header over its waiting cards: its name and how many. */
@Composable
fun SpaceHead(space: String, count: Int, modifier: Modifier = Modifier) {
    Row(modifier.padding(start = 4.dp, top = 4.dp).semantics(mergeDescendants = true) { heading() }, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(DecisionModel.spaceHead(space), style = MaterialTheme.typography.labelLarge, color = tc.muted, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("$count", style = MaterialTheme.typography.labelLarge, color = tc.faint)
    }
}

/**
 * What a card is about beyond its title: a command or a plan word for word,
 * folded to a few lines, tapped open whole. A plan's revision shows its
 * diff whole from the start. [prose]: an older tower's message, as it reads.
 */
@Composable
internal fun DetailBox(id: String, detail: String, whole: Boolean, prose: Boolean = false) {
    if (prose) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(tc.text.copy(alpha = 0.05f)).padding(14.dp)) {
            MarkdownText(detail, tc.text, style = MaterialTheme.typography.bodyMedium, document = true)
        }
        return
    }
    var open by remember(id) { mutableStateOf(whole) }
    var more by remember(id) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(tc.code)
            .then(if (more || open) Modifier.clickable(role = Role.Button, onClickLabel = if (open) "Fold it" else "Show it all") { open = !open } else Modifier)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            detail, Modifier.then(if (open && !whole) Modifier.heightIn(max = 320.dp).nestedScroll(TextScroll).verticalScroll(rememberScrollState()) else Modifier),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = tc.codeText,
            maxLines = if (open) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!open) more = it.hasVisualOverflow },
        )
        if (!whole && (more || open)) Text(if (open) "Fold ▴" else "Show it all ▾", style = MaterialTheme.typography.labelMedium, color = tc.faint)
    }
}

/** A "Merge all" the tower runs: where each PR stands, and Stop merging while it runs. */
@Composable
internal fun ChainBox(c: dev.herdertower.phone.api.MergeChain, onStop: (() -> Unit)?) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(tc.card).padding(12.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (c.running) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = tc.decisionInk)
                Spacer(Modifier.width(8.dp))
            }
            Text(dev.herdertower.phone.api.MergesApi.head(c), style = MaterialTheme.typography.labelLarge, color = tc.text, fontWeight = FontWeight.SemiBold)
        }
        c.links.forEach { l ->
            Text(
                dev.herdertower.phone.api.MergesApi.line(l), style = MaterialTheme.typography.bodySmall,
                color = when (l.step.step) {
                    "merged" -> tc.ok
                    "back" -> tc.failed
                    "waiting", "merging", "fixing" -> tc.decisionInk
                    else -> tc.muted
                },
                maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
        }
        // It comes where "Merge" stood when the merge was started somewhere else: a finger on its way there must not stop it.
        if (onStop != null) Row(Modifier.padding(top = 4.dp)) {
            val still = rememberStill(c.id)
            PillButton("Stop merging", Modifier.still(still), onClick = still.tap(JUST_HERE) { onStop() })
        }
    }
}

/** A merge whose answers are its PRs, one each (the tower's queue): no rows besides them. */
internal fun perPr(d: Decision): Boolean = d.kind == "merge" && d.options.size == d.prs.size && d.prs.isNotEmpty()

/** One of a merge's pull requests: its number, where it goes, its checks; Merge when each is merged by itself. */
@Composable
private fun PrRow(pr: DecisionPr, merge: (() -> Unit)?, onOpen: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tc.card)
            .clickable(role = Role.Button, onClickLabel = "Open #${pr.number} on GitHub", onClick = onOpen)
            .padding(start = 12.dp, end = if (merge != null) 6.dp else 12.dp, top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("#${pr.number}", style = MaterialTheme.typography.bodyMedium, color = tc.text, fontWeight = FontWeight.SemiBold)
        Text(
            "into ${pr.base.ifBlank { "its base" }}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = tc.muted, fontWeight = if (DecisionsApi.isProd(pr.base)) FontWeight.Bold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        DecisionModel.checks(pr)?.let { (word, tone) ->
            Text(
                word, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                color = when (tone) {
                    PrModel.Tone.Good -> tc.ok
                    PrModel.Tone.Bad -> tc.failed
                    else -> tc.decisionInk
                },
            )
        }
        if (merge != null) PillButton("Merge", onClick = merge)
    }
    PrAbout(pr, Modifier.padding(top = 2.dp))
    BreakingBox(pr.impact, Modifier.padding(top = 4.dp))
    if (scoreShown(pr.score, pr.impact)) PrModel.score(pr.score)?.let { (line, needs) -> ScoreLine(line, needs) }
    ValidationLine(pr.validation)
    QuietImpactLine(pr.impact)
    }
}

@Composable
internal fun DoneLine(d: Decision) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 40.dp)) {
        Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = tc.ok)
        Spacer(Modifier.width(8.dp))
        Text(if (d.state == "dismissed") "Dismissed" else "Answered", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
    }
}

/**
 * A card's answers; while one is [sending] they stay where they are and
 * can't be tapped. The one tapped shows it ([inButton]); an answer in the
 * user's own words has no button, so a line over them does.
 */
@Composable
private fun Sending(sending: Boolean, inButton: Boolean, answers: @Composable () -> Unit) {
    Box(contentAlignment = Alignment.Center) {
        Box(if (sending) Modifier.clearAndSetSemantics { contentDescription = "Sending your answer"; liveRegion = LiveRegionMode.Polite } else Modifier) { answers() }
        if (sending) Box(Modifier.matchParentSize().pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } }, contentAlignment = Alignment.Center) {
            if (!inButton) Row(
                Modifier.clip(CircleShape).background(tc.talk).padding(horizontal = 18.dp, vertical = 12.dp).clearAndSetSemantics {},
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = tc.onTalk)
                Spacer(Modifier.width(10.dp))
                Text("Sending…", style = MaterialTheme.typography.labelLarge, color = tc.onTalk, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/**
 * The last answer given here, above the card that took its place: what was
 * answered, and to what. It stays until the next answer, so nothing moves
 * under the thumb when it would go. One that didn't go in opens its card
 * ([onOpen]), where that isn't on screen already.
 */
@Composable
fun AnsweredRow(a: TowerSession.AnsweredHere, went: DecisionModel.Went, modifier: Modifier = Modifier, /** What became of the question they asked on it, once that is known. */ heard: AnswerLineModel.Heard = AnswerLineModel.Heard.Waits, onOpen: (() -> Unit)? = null) {
    val failed = went == DecisionModel.Went.Failed
    val told = heard != AnswerLineModel.Heard.Waits
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card)
            .then(if ((failed && !a.onHold || told) && onOpen != null) Modifier.clickable(role = Role.Button, onClickLabel = "Open this decision", onClick = onOpen) else Modifier)
            .padding(horizontal = 14.dp, vertical = 10.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (heard == AnswerLineModel.Heard.Nobody) Icon(Icons.Filled.Info, null, Modifier.size(18.dp), tint = tc.text)
        else when (went) {
            DecisionModel.Went.Reading, DecisionModel.Went.OnItsWay -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = tc.live)
            DecisionModel.Went.In, DecisionModel.Went.Asked -> Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = tc.ok)
            DecisionModel.Went.Failed -> Icon(Icons.Filled.ErrorOutline, null, Modifier.size(18.dp), tint = tc.failed)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(when (heard) { AnswerLineModel.Heard.Answered -> AnswerLineModel.ANSWERED; AnswerLineModel.Heard.Nobody -> AnswerLineModel.NOBODY; else -> DecisionModel.wentLine(a, went) }, style = MaterialTheme.typography.bodyMedium, color = if (failed) tc.failed else tc.text, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(a.decision.title, style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A decision answered a moment ago (or on its way in): one quiet line with a tick. */
@Composable
fun DecisionDone(d: Decision, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card).padding(horizontal = 14.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (d.state == "answering") CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = tc.live)
        else Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = tc.ok)
        Spacer(Modifier.width(10.dp))
        Text(
            (if (d.state == "answering") "On its way: " else "Answered: ") + d.title,
            style = MaterialTheme.typography.bodyMedium, color = tc.muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A decision waiting behind the open one: its title and what waits on it. Tap to open it. */
@Composable
fun DecisionRow(d: Decision, now: Long, onClick: () -> Unit, modifier: Modifier = Modifier, withSpace: Boolean = true) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card)
            .clickable(role = Role.Button, onClickLabel = "Open this decision", onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(d.title, style = MaterialTheme.typography.titleMedium, color = tc.text, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(DecisionModel.rowLine(d, now, withSpace), style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        DecisionModel.rowBack(d)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = tc.decisionInk, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    }
}

/**
 * A decision on hold: its title, the user's words in quotes, who held it and
 * since when, and "Back to waiting". Tap it to see the whole card (it can
 * still be answered, merged or dismissed while held).
 */
@Composable
fun HeldCard(
    d: Decision,
    now: Long,
    host: DecisionHost,
    onQuestion: (String) -> Unit,
    onSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    showSpace: Boolean = true,
) {
    var open by remember(d.id) { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card)
                .clickable(role = Role.Button, onClickLabel = if (open) "Fold this decision" else "Show this decision whole") { open = !open }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (showSpace && d.space.isNotBlank()) Text(d.space, style = MaterialTheme.typography.labelMedium, color = tc.faint, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(d.title, style = MaterialTheme.typography.titleMedium, color = tc.muted, fontWeight = FontWeight.SemiBold, maxLines = if (open) 6 else 2, overflow = TextOverflow.Ellipsis)
            DecisionModel.holdReason(d)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = tc.text) }
            Text(DecisionModel.holdLine(d), style = MaterialTheme.typography.bodySmall, color = tc.faint)
            if (DecisionModel.unholdable(d)) Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Back to waiting", primary = true) { host.unhold(d) }
            }
        }
        if (open) DecisionCard(d, now, host, onQuestion, onSession, showSpace = showSpace)
    }
}

/**
 * Answers just given that the tower offers to make standing rules: its own
 * words for the rule, one tap to send it, or not now. In a space's view only
 * that space's.
 */
@Composable
fun RuleOffers(session: TowerSession, space: String? = null, modifier: Modifier = Modifier) {
    val offers by session.ruleOffers.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snack = LocalSnack.current
    val shown = offers.filter { space == null || it.space == space }.takeLast(2)
    if (shown.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        shown.forEach { o ->
            var sending by remember(o.id) { mutableStateOf(false) }
            Card {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Make it a rule?", style = MaterialTheme.typography.labelLarge, color = tc.faint)
                    Text(o.text.removePrefix("Make this a rule: ").replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyMedium, color = tc.text)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // An offer comes up about where the answer was tapped, or where the offer before it was: a second tap meant for that does nothing here.
                        val make = rememberStill(o.id, !sending)
                        val drop = rememberStill(o.id)
                        PillButton(if (sending) "Sending…" else "Make it a rule", Modifier.still(make), primary = true, enabled = !sending, onClick = make.tap {
                            sending = true
                            scope.launch {
                                session.makeRule(o)
                                    .onSuccess { snack("Asked the tower: it shows as a behavior change when it's added.") }
                                    .onFailure { snack("Couldn't make it a rule: ${TowerSession.describe(it)}") }
                                sending = false
                            }
                        })
                        PillButton("Not now", Modifier.still(drop), onClick = drop.tap { session.dropRule(o) })
                    }
                }
            }
        }
    }
}

/** A question's risk and confidence in a line ("Risk medium (it reaches a remote service) · confidence 0.62 · yours: …"), amber when high. */
@Composable
fun ScoresLine(s: dev.herdertower.phone.api.Scores, modifier: Modifier = Modifier) {
    Text(
        dev.herdertower.phone.api.ScoringApi.text(s), modifier.semantics { contentDescription = dev.herdertower.phone.api.ScoringApi.text(s) },
        style = MaterialTheme.typography.bodySmall, color = if (s.high) tc.decisionInk else tc.muted,
        fontWeight = if (s.high) FontWeight.SemiBold else FontWeight.Normal,
    )
}
