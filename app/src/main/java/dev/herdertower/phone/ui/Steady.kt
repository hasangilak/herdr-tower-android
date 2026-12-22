package dev.herdertower.phone.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionsApi

/**
 * What an open card shows while the tower goes on writing about it. Words that
 * come late (a summary, a reason, the whole message) would make it higher and
 * move what the user is about to press: they wait until they are asked for.
 * What changes the question itself is never held back.
 */
object SteadyModel {
    /** Whether [now] asks something else than the card shows, or offers something else: then it is shown at once, whatever moves. */
    fun asksAnew(shown: Decision, now: Decision): Boolean =
        shown.id != now.id || !DecisionsApi.sameQuestion(shown, now) || (shown.scores?.high == true) != (now.scores?.high == true) ||
            shown.options.map { it.label to it.pick } != now.options.map { it.label to it.pick } || shown.prs.map { it.key } != now.prs.map { it.key }

    /** [now] with the words the card had: its state, its error and its PRs' checks are always the ones of now. */
    fun keep(shown: Decision, now: Decision): Decision = now.copy(
        title = shown.title, titleFull = shown.titleFull, asked = shown.asked, again = shown.again, askedBack = shown.askedBack, summary = shown.summary, detail = shown.detail, full = shown.full, scores = shown.scores,
        options = now.options.mapIndexed { i, o -> o.copy(why = shown.options.getOrNull(i)?.why ?: o.why) },
        prs = now.prs.mapIndexed { i, p -> shown.prs.getOrNull(i)?.let { p.copy(title = it.title, summary = it.summary, body = it.body) } ?: p },
    )

    /** The user's question on the card has its answer since the card shows it: more than [shown] does. */
    fun answered(shown: Decision, now: Decision): Boolean = now.askedBack.count { it.answered } > shown.askedBack.count { it.answered }

    /** What an answer on this card answers: when any of it changes, the finger was meant for something else. */
    fun asks(d: Decision, known: Map<String, dev.herdertower.phone.api.Pr>, set: String?): Any =
        listOf(d.id, d.title, d.again?.atMs, d.scores?.high == true, d.detail, d.full, set, d.prs.map { p -> known[p.key]?.let(PrModel::mergePrint) ?: p.checks })
}

/** A card as it is shown: [more] when words came since that wait ([answer]: the one to the user's question on it is among them), [showAll] shows them. */
class Steady(val shown: Decision, val more: Boolean, val answer: Boolean, val showAll: () -> Unit)

@Composable
fun rememberSteady(d: Decision): Steady {
    var base by remember(d.id) { mutableStateOf(d) }
    val since = remember(d.id) { android.os.SystemClock.uptimeMillis() }
    // While its answers rest anyway, everything goes in: a summary often comes right after the card.
    val anew = remember(base, d) { android.os.SystemClock.uptimeMillis() - since < STILL_MS || SteadyModel.asksAnew(base, d) }
    val shown = if (anew) d else SteadyModel.keep(base, d)
    SideEffect { if (anew && base != d) base = d }
    return Steady(shown, more = shown != d, answer = SteadyModel.answered(shown, d)) { base = d }
}
