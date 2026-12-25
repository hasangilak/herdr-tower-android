package dev.herdertower.phone.ui

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.herdertower.phone.api.TakenBack
import dev.herdertower.phone.api.TowerApiException
import dev.herdertower.phone.api.WaitingAnswer
import dev.herdertower.phone.data.Fate
import dev.herdertower.phone.data.TowerSession
import dev.herdertower.phone.data.Unsent
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/** What the line above the open card says of the last answer. Nothing is called answered before the tower has it. */
object AnswerLineModel {
    /**
     * Since when the line has something the user needs: Undo while the words
     * are read or the answer waits, Open for a question asked ([news]: when its
     * answer came, if it did), or that it didn't go in. 0 = nothing. Where only one line has
     * room it stands before a reply of the tower's that is older.
     */
    fun wantsAt(a: TowerSession.AnsweredHere, went: DecisionModel.Went, waits: Boolean, news: Long?): Long = when {
        a.over != null -> 0
        went == DecisionModel.Went.Asked -> maxOf(a.atMs, news ?: 0)
        went == DecisionModel.Went.Reading || went == DecisionModel.Went.Failed || waits -> a.atMs
        else -> 0
    }

    /**
     * Since when the Undo of [a] is the one that stood on this line before: [stood] is the card whose answer had it
     * last. 0 when that was another answer's: a second tap on that one's Undo must not take this one back too.
     */
    fun sameUndo(stood: String?, a: TowerSession.AnsweredHere): Long = if (stood == a.decision.id) a.atMs else 0

    fun held(h: TowerSession.HeldAnswer): String = (if (h.going) "Sending: " else "") + words(h.answer)

    fun done(a: TowerSession.AnsweredHere, went: DecisionModel.Went): String = when {
        a.over != null -> "Not sent. ${a.over}"
        went == DecisionModel.Went.Reading -> "Reading: ${words(a.answer)}"
        went == DecisionModel.Went.Asked -> "Asked: ${words(a.answer)}"
        went == DecisionModel.Went.Failed -> "Didn't go in: ${words(a.answer)}"
        went == DecisionModel.Went.OnItsWay -> "On its way: ${words(a.answer)}"
        else -> "Answered: ${words(a.answer)}"
    }

    /** What became of a question typed on a card. */
    enum class Heard { /** Its answer comes on the card. */ Waits, Answered, /** No answer comes by itself. */ Nobody }

    /** What became of the question [a] on [d]: of that one, though another one there has its answer, or reached nobody. */
    fun heard(d: dev.herdertower.phone.api.Decision, a: TowerSession.AnsweredHere): Heard {
        val q = d.askedBack.lastOrNull { it.words.trim() == a.answer.trim() }
        return when {
            q?.nobody == true -> Heard.Nobody
            q?.answered ?: (d.news != null) -> Heard.Answered
            d.unheard(a.answer) -> Heard.Nobody
            else -> Heard.Waits
        }
    }

    /** The same for the last answer, by the cards that are there: only its question's own mark counts, or that its answer came. */
    fun heardOf(a: TowerSession.AnsweredHere, all: List<dev.herdertower.phone.api.Decision>): Heard {
        val d = all.firstOrNull { a.asked && it.id == a.decision.id } ?: return Heard.Waits
        return heard(d, a).takeIf { it != Heard.Nobody || d.askedBack.any { q -> q.nobody } } ?: Heard.Waits
    }

    /** That in words. [large]: with very large letters only a few words fit beside "Open". */
    fun asked(d: dev.herdertower.phone.api.Decision, a: TowerSession.AnsweredHere, large: Boolean = false): String = when (heard(d, a)) {
        Heard.Answered -> if (large) "Answer ready" else ANSWERED
        Heard.Nobody -> if (large) "Nobody got it" else NOBODY
        Heard.Waits -> done(a, DecisionModel.Went.Asked)
    }

    const val ANSWERED = "Your question is answered"
    const val NOBODY = "Your question reached nobody"

    /** The words of theirs that the line of [a] has the Copy of: those of its own answer, not older ones for the same card. */
    fun unsentOf(a: TowerSession.AnsweredHere, all: List<Unsent>): Unsent? =
        if (a.over == null) null else all.filter { it.id == a.decision.id }.let { l -> l.firstOrNull { it.words.trim() == a.answer.trim() } ?: l.lastOrNull() }

    /** What the row of words says that are with no card any more: to which question, and what became of them. */
    fun unsent(u: Unsent): String = when (u.fate) {
        Fate.Refused -> "Your answer wasn't sent"
        Fate.Begun -> "You had begun an answer"
        else -> "Your answer may not have gone in"
    } + u.title.trim().ifEmpty { null }?.let { ": $it" }.orEmpty()

    /** "Your answer goes in when shop's turn ends". */
    fun waits(w: WaitingAnswer): String = "Your answer goes in when ${w.name.trim().ifEmpty { w.session }}'s turn ends"

    /** The same where one line has room for it. */
    fun waitsShort(w: WaitingAnswer): String = "Goes in after ${w.name.trim().ifEmpty { w.session }}'s turn"

    /** Of an answer to [d] that came back while another card is open: that it didn't go in is said only when that is known. [large]: with very large letters. */
    fun wrong(d: dev.herdertower.phone.api.Decision, large: Boolean = false): String =
        if (d.error == TowerSession.UNSURE) (if (large) "Maybe not in" else "An answer may not have gone in") else if (large) "Didn't go in" else "An answer didn't go in"

    /** What it says, in quotes. */
    fun says(w: WaitingAnswer): String = "“${words(w.answer)}”"

    /** What came of taking [w] back: null when all of it is back; [name] is a session's, by its address. */
    fun back(r: TakenBack, name: (String) -> String): String? =
        r.wentIn.takeIf { it.isNotEmpty() }?.let { "Taken back, but ${it.joinToString(" and ", transform = name)} had it already." }

    /** Why it couldn't be taken back. */
    fun notBack(e: Throwable, clock: (Long) -> String = { dayClock(it) }): String = when {
        e is TowerSession.WentIn -> if (e.atMs != null && e.atMs > 0) "Too late: your answer went in at ${clock(e.atMs)}." else "Too late: your answer went in already."
        (e as? TowerApiException)?.status == 404 -> "Too late: this is over already."
        !TowerSession.neverWentIn(e) -> "The connection broke, so it isn't known yet whether your answer was taken back."
        else -> "It couldn't be taken back: ${TowerSession.describe(e)}"
    }

    /** How much of the time to take it back is left, 1 to 0. */
    fun left(h: TowerSession.HeldAnswer, now: Long): Float = if (h.forMs <= 0) 0f else (1f - (now - h.fromMs).toFloat() / h.forMs).coerceIn(0f, 1f)

    private fun words(s: String) = s.trim().replace(Regex("\\s+"), " ")
}

/** The answer just given, while it can be taken back: a ring that runs out, and Undo. */
@Composable
fun HeldLine(h: TowerSession.HeldAnswer, onUndo: () -> Unit) = Line(
    lead = {
        val left = remember(h.decision.id, h.fromMs) { Animatable(AnswerLineModel.left(h, System.currentTimeMillis())) }
        LaunchedEffect(h.decision.id, h.fromMs) { left.animateTo(0f, tween((left.value * h.forMs).toInt(), easing = LinearEasing)) }
        if (h.going) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = tc.live)
        else CircularProgressIndicator({ left.value }, Modifier.size(18.dp).clearAndSetSemantics {}, strokeWidth = 2.dp, color = tc.text, trackColor = tc.edge)
    },
    text = AnswerLineModel.held(h), about = FaceModel.face(h.decision).head,
) {
    // On its way there is no Undo any more, but its room stays: with large letters the button makes the line's height, and the card under it would take the rest.
    TextButton(onClick = onUndo, enabled = !h.going, modifier = Modifier.heightIn(min = 48.dp).then(if (h.going) Modifier.alpha(0f).clearAndSetSemantics {} else Modifier)) {
        Text("Undo", color = tc.text, fontWeight = FontWeight.SemiBold)
    }
}

/** An answer that came back while another card is open: that one stays, this says so and opens it. */
@Composable
fun WrongLine(d: dev.herdertower.phone.api.Decision, onOpen: () -> Unit) = Line(
    lead = { Icon(Icons.Filled.Info, null, Modifier.size(18.dp), tint = tc.text) },
    text = AnswerLineModel.wrong(d, large = LocalDensity.current.fontScale > 1.3f), about = FaceModel.face(d).head,
) { LineButton("Open", d.id, "Open its card", onClick = onOpen) }

/** What the user asked on a card that isn't open now ([d]): that it was taken for a question, then that its answer is there, or that nobody got it. */
@Composable
fun AskedLine(d: dev.herdertower.phone.api.Decision, a: TowerSession.AnsweredHere, onOpen: () -> Unit) {
    val heard = AnswerLineModel.heard(d, a)
    val waits = heard == AnswerLineModel.Heard.Waits
    Line(
        lead = { Icon(if (waits) Icons.Filled.Check else Icons.Filled.Info, null, Modifier.size(18.dp), tint = if (waits) tc.ok else if (heard == AnswerLineModel.Heard.Answered) tc.live else tc.text) },
        text = AnswerLineModel.asked(d, a, large = LocalDensity.current.fontScale > 1.3f), about = if (waits) "The answer comes on its card" else FaceModel.face(d).head,
    ) { LineButton("Open", d.id, "Open its card", onClick = onOpen) }
}

/**
 * What a command did, where only one line has room for it: the thing that was
 * opened and Undo, not the user's own words. A tap reads the whole of it.
 */
@Composable
fun ActLine(act: dev.herdertower.phone.api.Act, taking: ActUndo, onRead: () -> Unit) {
    Line(
        lead = { Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = if (act.undone) tc.faint else tc.ok) },
        text = act.said, about = act.request?.text?.trim()?.takeIf { it.isNotEmpty() }?.let { "You: $it" } ?: "Read what it did",
        onRead = onRead,
    ) { if (act.undoable) LineButton(if (taking.busy) "Undoing…" else "Undo", act.id, "Undo: ${act.said}", enabled = !taking.busy) { taking.undo() } }
    taking.Asks()
}

/**
 * The last answer the tower took, and "Make it a rule" when it can be one.
 * While it isn't in yet, Undo stays where it was: its words are read first,
 * or it waits ([waits]) for its session's turn to end.
 */
@Composable
fun SentLine(
    a: TowerSession.AnsweredHere, went: DecisionModel.Went, rule: TowerSession.RuleOffer?, session: TowerSession, waits: WaitingAnswer? = null, host: DecisionHost? = null,
    undo: UndoStood = UndoStood(), tight: Boolean = false, onBack: (String) -> Unit = {},
) {
    val back = waits ?: if (went == DecisionModel.Went.Reading) WaitingAnswer(decision = a.decision.id, answer = a.answer, atMs = a.atMs) else null
    if (back != null && host != null && a.over == null) {
        val large = LocalDensity.current.fontScale > 1.3f
        return Line(
            lead = { if (waits == null) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = tc.live) else WaitsIcon() },
            text = if (waits == null) AnswerLineModel.done(a, went) else (if (large) "Goes in later: " else "") + a.answer.trim().replace(Regex("\\s+"), " "),
            about = if (waits == null) FaceModel.face(a.decision).head else if (tight) AnswerLineModel.waitsShort(waits) else AnswerLineModel.waits(waits), aboutLines = if (tight) 1 else 2,
        ) { UndoWaiting(back, host, onBack, since = AnswerLineModel.sameUndo(undo.of, a), of = back.target) }
    }
    var asking by remember(a.decision.id) { mutableStateOf(false) }
    Line(
        lead = {
            when {
                a.over != null || went == DecisionModel.Went.Failed -> Icon(Icons.Filled.Info, null, Modifier.size(18.dp), tint = tc.text)
                went == DecisionModel.Went.OnItsWay -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = tc.live)
                else -> Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = tc.ok)
            }
        },
        text = AnswerLineModel.done(a, went), about = if (a.lost && a.onHold) "Its card was put on hold meanwhile" else FaceModel.face(a.decision).head,
    ) {
        // The user's own words, and no card is left to find them on.
        val own = AnswerLineModel.unsentOf(a, session.unsent.collectAsStateWithLifecycle().value)
        val context = LocalContext.current
        val snack = LocalSnack.current
        if (own != null) LineButton("Copy", own.id, "Copy what you typed") { copyWords(context, own.words); copiedSay(snack); session.unsentDone(own.id, own.words) }
        else if (rule != null) LineButton("Make it a rule", rule.id) { asking = true }
    }
    if (asking && rule != null) RuleDialog(rule, session) { asking = false }
}

/** An answer that waits for its session's turn to end, for as long as it does: below the queue, for these come and go by themselves. */
@Composable
fun WaitsRow(w: WaitingAnswer, host: DecisionHost, onBack: (String) -> Unit) = Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card).heightIn(min = 56.dp).padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
) {
    WaitsIcon()
    Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(AnswerLineModel.waits(w), style = MaterialTheme.typography.bodyMedium, color = tc.text, fontWeight = FontWeight.Medium)
        Text(AnswerLineModel.says(w), style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    UndoWaiting(w, host, onBack)
}

/** Android says it by itself since 13. */
private fun copiedSay(snack: (String) -> Unit) {
    if (android.os.Build.VERSION.SDK_INT < 33) snack("Copied.")
}

/** Words the user sent that never went in, with no card left to find them on: they stay here until they are copied or put away. */
@Composable
fun UnsentRow(u: Unsent, session: TowerSession) = Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card).padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
) {
    val context = LocalContext.current
    val snack = LocalSnack.current
    Row(Modifier.padding(end = 10.dp).semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(Icons.Filled.Info, null, Modifier.size(18.dp), tint = tc.text)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(AnswerLineModel.unsent(u), style = MaterialTheme.typography.bodyMedium, color = tc.text, fontWeight = FontWeight.Medium)
            Text("“${u.words.trim()}”", style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        LineButton("Put away", "away" to u.line, "Put away what you typed") { session.unsentDone(u.id, u.words) }
        LineButton("Copy", u.line, "Copy what you typed") { copyWords(context, u.words); copiedSay(snack); session.unsentDone(u.id, u.words) }
    }
}

/** Whose answer had its Undo above the card last. Not one that is only on its way: it has no Undo any more. */
class UndoStood {
    var of: String? = null
        private set

    fun stands(h: TowerSession.HeldAnswer) { if (!h.going) of = h.decision.id }
}

/** So long after an answer was sent, its Undo is still the one that stood there before. */
private const val SAME_UNDO_MS = 1_500L

/** It can wait for an hour: nothing turns that long. */
@Composable
private fun WaitsIcon() = Icon(Icons.Filled.Schedule, null, Modifier.size(18.dp), tint = tc.live)

/** The button of a line that can say something else by itself (Undo goes, Open comes): a tap counts only for what stood there already. [of]: what it is about. */
@Composable
private fun LineButton(label: String, of: Any, name: String = label, enabled: Boolean = true, onClick: () -> Unit) {
    val still = rememberStill(label to of)
    val snack = LocalSnack.current
    TextButton(
        onClick = { if (still.press() is Press.Not) snack("This line had only just changed. Please tap $label again.") else onClick() },
        enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).still(still).semantics { contentDescription = name },
    ) { Text(label, color = tc.text, fontWeight = FontWeight.SemiBold) }
}

/**
 * It can take another one's place by itself (another row's, a reply's of the
 * tower's), so a tap counts only for the one that stood there. [since]: above
 * the card, when its answer was sent, if its own Undo stood there just before:
 * a tap in that moment means this one. 0: something else did.
 */
@Composable
private fun UndoWaiting(w: WaitingAnswer, host: DecisionHost, onBack: (String) -> Unit, since: Long = 0, /** Which Undo it is: above the card the last answer's, whatever time the tower gives it later. */ of: Any = w.target to w.atMs) {
    val still = rememberStill(of)
    val snack = LocalSnack.current
    val busy = w.target in host.takingBack
    TextButton(
        onClick = { if (still.press() is Press.Not && System.currentTimeMillis() - since > SAME_UNDO_MS) snack("This line had only just moved here. Please tap Undo again.") else host.takeBack(w, onBack) }, enabled = !busy,
        modifier = Modifier.heightIn(min = 48.dp).still(still).semantics { contentDescription = "Undo your answer ${AnswerLineModel.says(w)}" },
    ) { Text("Undo", color = if (busy) tc.muted else tc.text, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun RuleDialog(o: TowerSession.RuleOffer, session: TowerSession, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val snack = LocalSnack.current
    var sending by remember { mutableStateOf(false) }
    CoversCards()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Make it a rule?") },
        text = { Text(o.text.removePrefix("Make this a rule: ").replaceFirstChar { it.uppercase() }) },
        confirmButton = {
            TextButton(enabled = !sending, onClick = {
                sending = true
                scope.launch {
                    session.makeRule(o)
                        .onSuccess { snack("Asked the tower: it shows as a behavior change when it's added.") }
                        .onFailure { snack("Couldn't make it a rule: ${TowerSession.describe(it)}") }
                    onClose()
                }
            }) { Text(if (sending) "Sending…" else "Make it a rule") }
        },
        dismissButton = { TextButton(onClick = { session.dropRule(o); onClose() }) { Text("No") } },
    )
}

@Composable
private fun Line(lead: @Composable () -> Unit, text: String, about: String, aboutLines: Int = 1, onRead: (() -> Unit)? = null, action: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card).then(if (onRead != null) Modifier.clickable(role = Role.Button, onClickLabel = "Read the whole of it", onClick = onRead) else Modifier).heightIn(min = 52.dp).padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) { lead() }
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Text(text, style = MaterialTheme.typography.bodyMedium, color = tc.text, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (LocalDensity.current.fontScale <= 1.3f) Text(about, style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = aboutLines, overflow = TextOverflow.Ellipsis)
        }
        action()
    }
}
