package dev.herdertower.phone.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionsApi
import dev.herdertower.phone.api.Question

/**
 * What an open card shows while the tower goes on with it. Whatever comes
 * late (a summary, the whole message, other answers, another question under
 * the same card) would make it higher or put another answer under the
 * finger: the card stays as it came up, says that there is something new, and
 * shows it when it is asked to. A press on something that doesn't hold any
 * more sends nothing.
 */
object SteadyModel {
    /** What came since the card shows what it shows. */
    enum class News { None, /** More words for the same question. */ Words, /** Other answers to it, or other names for them. */ Answers, /** It asks something else: none of its answers counts. */ Changed }

    /** Another card, or this one asked again after it was over: shown at once. */
    fun asksAnew(shown: Decision, now: Decision): Boolean = shown.id != now.id || !DecisionsApi.sameAsking(shown, now)

    /**
     * [now] as the card showed it: its state, its error and its PRs' checks
     * are always the ones of now, and so is a risk that turned out high. A PR
     * that joined a merge waits: a press merges the ones it was meant for.
     */
    fun keep(shown: Decision, now: Decision): Decision = now.copy(
        kind = shown.kind, title = shown.title, titleFull = shown.titleFull, asked = shown.asked, again = shown.again, askedBack = shown.askedBack,
        summary = shown.summary, detail = shown.detail, full = shown.full, scores = if (now.scores?.high == true) now.scores else shown.scores,
        options = shown.options, pick = shown.pick, sends = shown.sends,
        prs = shown.prs.map { s -> now.prs.firstOrNull { it.key == s.key }?.copy(title = s.title, summary = s.summary, body = s.body) ?: s },
    )

    fun news(shown: Decision, now: Decision): News = when {
        !same(shown, now) || shown.prs.any { s -> now.prs.none { it.key == s.key } } -> News.Changed
        shown.kind != "merge" && answers(shown) != answers(now) -> News.Answers
        keep(shown, now) != now -> News.Words
        else -> News.None
    }

    /** A merge asks for its PRs: another one joining it changes its words, not what a press on it merges. */
    private fun same(shown: Decision, now: Decision) =
        if (shown.kind == "merge" && now.kind == "merge") true else DecisionsApi.sameQuestion(shown.copy(scores = now.scores), now)

    /** Another text behind the same words is another answer. */
    private fun answers(d: Decision) = d.options.mapIndexed { i, o -> Triple(o.label, o.pick, DecisionsApi.sentWith(d, i)) }

    /** The same for a question set whose options are the card's answers ([DecisionModel.blockedSet]). */
    fun news(shown: Question?, now: Question?): News = when {
        shown == null -> if (now == null) News.None else News.Answers
        now == null || now.id != shown.id || asks(now) != asks(shown) -> News.Changed
        offers(now) != offers(shown) -> News.Answers
        else -> News.None
    }

    private fun asks(q: Question) = q.tabs.map { it.question }
    private fun offers(q: Question) = answers(DecisionModel.blockedCard(q))

    /** The user's question on the card has its answer since the card shows it: more than [shown] does. */
    fun answered(shown: Decision, now: Decision): Boolean = now.askedBack.count { it.answered } > shown.askedBack.count { it.answered }

    /** A question of theirs reached nobody since the card shows it, by the question's own mark. */
    fun nobody(shown: Decision, now: Decision): Boolean = now.askedBack.any { a -> a.nobody && shown.askedBack.none { it.n == a.n && it.nobody } }

    /** What an answer on this card answers: when any of it changes, the finger was meant for something else. */
    fun asks(d: Decision, known: Map<String, dev.herdertower.phone.api.Pr>, set: String?): Any =
        listOf(d.id, d.title, d.again?.atMs, d.scores?.high == true, d.detail, d.full, set, d.prs.map { p -> known[p.key]?.let(PrModel::mergePrint) ?: p.checks })

    /** Said when a press sent nothing because of [news]; tapped, it shows what is new. */
    fun notSent(news: News): String = if (news == News.Answers) OUT_OF_DATE else CHANGED
    val NOT_SENT get() = setOf(OUT_OF_DATE, CHANGED)
    const val OUT_OF_DATE = "Nothing sent: that answer is out of date.\nShow the new ones ▾"
    const val CHANGED = "Nothing sent: this has changed meanwhile.\nShow it ▾"

    /** What the card's small button says while [news] waits ([short]: large letters); null when nothing does. */
    fun word(news: News, answered: Boolean, short: Boolean): String? = when {
        news == News.None -> null
        news != News.Changed && answered -> "Answer ▾"
        short -> "New ▾"
        news == News.Changed -> "This changed ▾"
        news == News.Answers -> "New answers ▾"
        else -> "New details ▾"
    }
}

/** A card as it is shown: [shown], with [set] as its answers' question set when it has one ([liveSet]: as that is now). */
class Steady(
    val shown: Decision,
    private val now: Decision,
    val set: Question?,
    val liveSet: Question?,
    val showAll: () -> Unit,
) {
    val news: SteadyModel.News = maxOf(SteadyModel.news(shown, now), SteadyModel.news(set, liveSet))
    val more: Boolean get() = news != SteadyModel.News.None
    /** The answer to the user's question on it is among the news. */
    val answer: Boolean = SteadyModel.answered(shown, now)
    /** That a question of theirs reached nobody is, and no answer to another one. */
    val nobody: Boolean = !answer && SteadyModel.nobody(shown, now)
    /** There are words among them, not only other answers: they are read in the details. */
    val words: Boolean = shown.copy(options = now.options, pick = now.pick, sends = now.sends) != now

    /** Whether the answer the card calls [label] still is one (null: a press that goes by something else, a merge's PRs). */
    fun takes(label: String?): Boolean = when {
        news == SteadyModel.News.Changed -> false
        label == null || news != SteadyModel.News.Answers -> true
        // (And the text it was read with: the tower isn't asked about that for a set.)
        set != null && liveSet != null -> DecisionModel.blockedOptions(liveSet).any { it.label == label } && DecisionsApi.sentWith(liveSet, label) == DecisionsApi.sentWith(set, label)
        else -> DecisionsApi.placeOf(now, shown, shown.options.indexOfFirst { it.label == label }) != null
    }

    /** The same for the own button of the PR [key] on a merge card ("Resolve conflicts"): while it sends what the card says. */
    fun takesFor(key: String): Boolean = takes(null) && DecisionsApi.sendsOf(now, key)?.text == DecisionsApi.sendsOf(shown, key)?.text
}

/** What one open card shows, over time. Without a clock or a screen of its own. */
class Keeping {
    private var base: Pair<Decision, Question?>? = null
    private var since = 0L
    /** It has just come up, or the user has just come back to it: until the queue is one of now, it shows whatever that says. */
    private var loose = true

    /** The user comes back to the app: nobody has read this yet. */
    fun front() { loose = true }

    /** [d] as it is now, and what of it shows; [onShow]: the user asked for what is new. */
    fun look(d: Decision, set: Question?, current: Boolean, atMs: Long, onShow: () -> Unit = {}): Steady {
        if (loose && current) {
            loose = false
            since = atMs
            base = null
        }
        val b = base
        if (b != null && SteadyModel.asksAnew(b.first, d)) since = atMs
        // While its answers rest anyway, everything goes in: a summary often comes right after the card.
        val shows = if (b == null || loose || atMs - since < STILL_MS) d to set else b
        base = shows
        return Steady(SteadyModel.keep(shows.first, d), d, shows.second, set) {
            base = null
            onShow()
        }
    }
}

@Composable
fun rememberSteady(d: Decision, set: Question?): Steady {
    val keeping = remember(d.id) { Keeping() }
    var turn by remember(d.id) { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        keeping.front()
        turn++
    }
    val current = LocalCurrent.current
    return remember(keeping, turn, d, set, current) {
        keeping.look(d, set, current, android.os.SystemClock.uptimeMillis()) { turn++ }
    }
}
