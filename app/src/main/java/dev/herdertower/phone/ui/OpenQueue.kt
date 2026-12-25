package dev.herdertower.phone.ui

import dev.herdertower.phone.api.DecisionsApi
import androidx.compose.runtime.DisposableEffect
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.offset
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.MissionsApi
import dev.herdertower.phone.data.Link
import dev.herdertower.phone.data.TowerSession
import dev.herdertower.phone.tower
import dev.herdertower.phone.orb.OrbGlyph
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A line above the open card with its gap, also in large letters. */
private val LINE = 72.dp

/** Kept free under the list. */
private val UNDER = 8.dp

/**
 * The queue as one card at a time: the open decision stands on the bottom
 * edge, its answers under the thumb, and what else there is to say (the
 * connection, the tower's last reply, the answer just given) stands above it,
 * so nothing that comes or goes moves an answer. The others wait below.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OpenQueue(
    session: TowerSession,
    onQuestion: (String) -> Unit,
    onSession: (String) -> Unit,
    onChat: () -> Unit,
    onRepair: () -> Unit,
    /** A decision to open (its notification was tapped), and that it was. */
    open: String? = null,
    onOpened: () -> Unit = {},
) {
    val decisions by session.decisions.collectAsStateWithLifecycle()
    val onHold by session.onHold.collectAsStateWithLifecycle()
    var heldOpen by rememberSaveable { mutableStateOf(false) }
    val missions by session.missions.collectAsStateWithLifecycle()
    val link by session.link.collectAsStateWithLifecycle()
    val host = rememberDecisionHost(session)
    val feel = rememberFeel()
    UndoFor(host, feel)
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(open) {
        if (open != null) {
            picked = open
            onOpened()
        }
    }
    // The card open now stays open until it's answered or the app was left for a while, wherever the tower sorts it meanwhile.
    var showing by rememberSaveable { mutableStateOf<String?>(null) }
    var cameAt by rememberSaveable { mutableLongStateOf(System.currentTimeMillis()) }
    var leftAt by rememberSaveable { mutableLongStateOf(0L) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        // (An answer that waits is sent when the app leaves the screen, by the session: a turned phone stops this one too, and isn't leaving.)
        leftAt = System.currentTimeMillis()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        if (leftAt > 0 && System.currentTimeMillis() - leftAt > AWAY_MS) {
            showing = null
            picked = null
            cameAt = System.currentTimeMillis()
            scope.launch { list.scrollToItem(0) }
        }
        leftAt = 0
    }
    val now = rememberNow(decisions.isNotEmpty())
    val reach = link is Link.Live
    // An answer that can still be taken back, or is on its way: its card is off the queue already.
    val held by session.heldAnswers.collectAsStateWithLifecycle()
    // An empty queue means something only when it was read in this connection.
    val current by session.queueCurrent.collectAsStateWithLifecycle()
    val readAt by session.queueAt.collectAsStateWithLifecycle()
    val rules by session.ruleOffers.collectAsStateWithLifecycle()
    val waiting = decisions.filter { d -> d.yours && held.none { it.decision.id == d.id } }
    // One that didn't go in comes back to the front, and says why.
    val wrong = waiting.lastOrNull { it.error != null }?.id
    val wrongAt = rememberSaveable(wrong) { System.currentTimeMillis() }
    LaunchedEffect(wrong) {
        if (wrong != null) {
            // The card that is open stays: a line above it says so then. (A notification may just have opened another one, too.)
            if (open == null && (showing == null || showing == wrong)) picked = wrong
            feel(Feel.Wrong)
        }
    }
    val answered by session.answeredHere.collectAsStateWithLifecycle()
    val done = answered?.takeIf { it.atMs >= cameAt }
    val later = DecisionsApi.waitingAnswers(session.answersWaiting.collectAsStateWithLifecycle().value)
    // The last one given here has its Undo above the card already (in large letters that line is too short to say it all).
    val doneWaits = done?.let { a -> later.firstOrNull { it.target == a.decision.id } }
    var saidAbove by remember { mutableStateOf(false) }
    val laterBelow = if (saidAbove && LocalDensity.current.fontScale <= 1.3f) later - setOfNotNull(doneWaits) else later
    // (The line above the card has a Copy for the last one.)
    val unsent by session.unsent.collectAsStateWithLifecycle()
    val unsentBelow = if (saidAbove && done?.over != null) unsent - setOfNotNull(AnswerLineModel.unsentOf(done, unsent)) else unsent
    val busy = decisions.filter { d -> (d.state == "answering" || d.state == "answered") && d.id != done?.decision?.id && held.none { it.decision.id == d.id } && later.none { it.target == d.id } }
    val focus = DecisionModel.focus(waiting, picked, showing).first
    val missed = waiting.lastOrNull { (it.error != null || done?.lost == true && it.id == done.decision.id) && it.id != focus?.id }
    val rest = waiting.filter { it.id != focus?.id }
    if (focus != null) LaunchedEffect(focus.id, focus.news != null, done) { session.backSeen(focus) }
    val place = remember { Place() }
    val gone = place.now(session, waiting, focus, picked)
    LaunchedEffect(focus?.id, picked) {
        val before = showing
        showing = focus?.id
        if (focus == null || before == focus.id) return@LaunchedEffect
        if (before == null) return@LaunchedEffect
        if (picked == focus.id) list.animateScrollToItem(0) else if (list.canScrollBackward) list.scrollToItem(0)
    }
    var stood by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(focus?.id) {
        picked = DecisionModel.stillPicked(picked, stood, focus?.id)
        stood = focus?.id
    }

    Column(Modifier.fillMaxSize()) {
        // The line under the bar says since when; for the moment before it, and beside the card for a lost pairing, the bar does.
        val asOf = if (current || LocalLinkSays.current?.repair == false) null else readAt.takeIf { it > 0 }?.let { "as of ${dayClock(it)}" }
        SlimBar(if (current || waiting.isNotEmpty()) FaceModel.title(waiting.size) else FaceModel.CANT_TELL, waiting.isNotEmpty(), asOf ?: MissionsApi.working(missions).takeIf { it > 0 && current }?.let { "$it working" }.orEmpty())
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val view = maxHeight
            val typing = WindowInsets.isImeVisible
            // The next ones show their label under the card where there is room for it: the count at the top says it anyway.
            // Kept free also while none waits: the answers must not move when one comes or goes.
            val peek = if (view < 460.dp) 0.dp else 26.dp
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = UNDER), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "now") {
                    val whole = view - peek - if (peek > 0.dp) 16.dp else 8.dp
                    val share = (whole / view).coerceIn(0.1f, 1f)
                    Column(Modifier.fillParentMaxHeight(share), verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom)) {
                        // A lost connection is a line at the top; only what the user has to do something about stands here.
                        if (LinkModel.connectionNotice(link)?.action == NoticeAction.Repair || rememberLocalNetwork { }.needed) ConnectionNotice(link, session, onRepair)
                        val last = held.lastOrNull()
                        val undo = remember { UndoStood() }
                        if (last != null) SideEffect { undo.stands(last) }
                        // Little room, or large letters: one line above the card at a time, so the question under it stays whole.
                        val tight = view < 460.dp || LocalDensity.current.fontScale > 1.3f
                        // On its side a small phone (or any with large letters) has room for that line or for a question of two lines, not for both:
                        // the next card's answers wait until Undo is gone, and what went in is not said again.
                        val tiny = view < if (LocalDensity.current.fontScale > 1.3f) 200.dp else 170.dp
                        if (tiny && done?.over != null) {
                            val snack = LocalSnack.current
                            LaunchedEffect(done) { snack(AnswerLineModel.done(done, DecisionModel.went(done, decisions))) }
                        }
                        val asked = if (done?.asked == true) rest.firstOrNull { it.id == done.decision.id } else null
                        // Whether the last answer has a line at all: not while its card is the open one.
                        val says = !tiny && done != null && (asked != null || waiting.none { it.id == done.decision.id })
                        val went: @Composable () -> Unit = {
                            if (says && asked != null) AskedLine(asked, done!!) { picked = asked.id }
                            else if (says && done != null) {
                                SentLine(done, DecisionModel.went(done, decisions), rules.firstOrNull { it.id == done.decision.id }, session, doneWaits, host, undo, tight) { picked = it }
                                DisposableEffect(Unit) {
                                    saidAbove = true
                                    onDispose { saidAbove = false }
                                }
                            }
                        }
                        val heard = asked?.let { AnswerLineModel.heard(it, done!!) }
                        // (That nobody got it has no time of its own: the card's line keeps the question's. It counts from when it is seen here.)
                        val heardAt = rememberSaveable(asked?.id, heard) { System.currentTimeMillis() }
                        val wantsAt = if (!says || done == null) 0 else AnswerLineModel.wantsAt(done, DecisionModel.went(done, decisions), doneWaits != null, if (heard == AnswerLineModel.Heard.Nobody) heardAt else asked?.takeIf { it.news != null }?.again?.atMs)
                        val below: @Composable () -> Unit = { if (missed != null) WrongLine(missed) { picked = missed.id } else went() }
                        // A lost connection has its line at the top already; and in large letters what can go wrong needs the room more than a reply does (what a command did is said for a moment, with its Undo).
                        val risky = LocalDensity.current.fontScale > 1.3f && focus?.let { FaceModel.warning(it, LocalImpact.current) } != null
                        if (tight && last == null && LocalLinkSays.current != null) below()
                        else if (!tight || last == null) ReplySlot(
                            session, onChat, Modifier.heightIn(max = view * if (tight) 0.3f else 0.45f), wrongAt = if (!tight) 0 else if (missed != null) wrongAt else wantsAt, short = tight, onlyUndo = risky, otherwise = { if (tight) below() },
                        )
                        if (last != null) HeldLine(last) {
                            session.takeBack()?.let {
                                feel(Feel.Back)
                                picked = it.decision.id
                                if (it.typed) host.wordsBack(it.decision)
                            }
                        } else if (!tight) below()
                        // By its own key: what was unfolded in one card isn't unfolded in the next.
                        Box(Modifier.weight(1f, fill = false).keeping(place, last), contentAlignment = Alignment.BottomCenter) {
                            if (gone != null) Receipt(gone, session, host)
                            else if (focus != null) key(focus.id) {
                                OpenCard(focus, now, host, onQuestion, onSession, room = view, least = (view - UNDER) * share - LINE * if (tight) 1 else 2, modifier = Modifier.onSizeChanged { place.high = it.height }, answers = (!typing || view > 300.dp) && !(tiny && last != null))
                            } else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!current || unsentBelow.isEmpty()) Text(
                                    if (current) "The next one shows here." else if (readAt > 0) "Nothing waited at ${dayClock(readAt)}." else if (reach) "Reading your queue…" else "Your queue shows here when the Mac can be reached.",
                                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 24.dp), style = MaterialTheme.typography.bodyLarge, color = tc.muted,
                                )
                                // In the card's place, under the thumb: under it they would be off the screen.
                                unsentBelow.forEach { key(it.line) { UnsentRow(it, session) } }
                            }
                        }
                    }
                }
                if (rest.isNotEmpty()) {
                    item(key = "more") { SectionLabel("${rest.size} more waiting") }
                    items(rest, key = { "r" + it.id }) { d -> WaitingRow(d, now) { picked = d.id } }
                }
                items(laterBelow, key = { "w" + it.target }) { w -> WaitsRow(w, host) { picked = it } }
                if (focus != null || gone != null) items(unsentBelow, key = { "u" + it.line }) { UnsentRow(it, session) }
                // Answered elsewhere, or by the tower.
                items(busy, key = { "b" + it.id }) { DecisionDone(it) }
                if (onHold.isNotEmpty()) {
                    item(key = "held") {
                        TextButton(onClick = { heldOpen = !heldOpen }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(DecisionModel.holdLabel(onHold.size) + if (heldOpen) "  ▴" else "  ▾", color = tc.muted)
                        }
                    }
                    if (heldOpen) items(onHold, key = { "h" + it.id }) { d -> HeldRow(d, now, host, onQuestion, onSession, room = view) }
                }
            }
        }
    }
    host.Dialogs()
}

/** Answers from [host] can be taken back for a moment, and are felt. */
@Composable
fun UndoFor(host: DecisionHost, feel: (Feel) -> Unit, on: Boolean = true) {
    val context = LocalContext.current
    LaunchedEffect(host, feel, on) {
        if (!on) return@LaunchedEffect
        host.feel = feel
        // Whoever asked Android for more time to act gets it here too.
        val most = context.getSystemService(AccessibilityManager::class.java)
        host.undoMs = most?.getRecommendedTimeoutMillis(TowerSession.UNDO_MS.toInt(), AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT)?.toLong() ?: TowerSession.UNDO_MS
    }
}

/**
 * A space's own decisions in its view, as the queue shows them: the open
 * card, the line of the answer just given, the others a row each, and those
 * on hold. [onTop] is asked when another card opens, to bring it into view.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpaceCards(
    session: TowerSession,
    space: String,
    decisions: List<Decision>,
    onHold: List<Decision>,
    done: TowerSession.AnsweredHere?,
    now: Long,
    host: DecisionHost,
    room: Dp,
    onQuestion: (String) -> Unit,
    onSession: (String) -> Unit,
    onTop: () -> Unit,
    /** What the space's tower says, under the open card and its line. */
    reply: @Composable () -> Unit = {},
) {
    val feel = rememberFeel()
    UndoFor(host, feel)
    val held by session.heldAnswers.collectAsStateWithLifecycle()
    val rules by session.ruleOffers.collectAsStateWithLifecycle()
    var picked by rememberSaveable(space) { mutableStateOf<String?>(null) }
    var showing by rememberSaveable(space) { mutableStateOf<String?>(null) }
    val waiting = decisions.filter { d -> d.yours && held.none { it.decision.id == d.id } }
    val wrong = waiting.lastOrNull { it.error != null }?.id
    LaunchedEffect(wrong) {
        if (wrong != null) {
            // As in the queue: the card that is open stays, a line says so.
            if (showing == null || showing == wrong) picked = wrong
            feel(Feel.Wrong)
        }
    }
    val focus = DecisionModel.focus(waiting, picked, showing).first
    val rest = waiting.filter { it.id != focus?.id }
    LaunchedEffect(focus?.id) {
        picked = DecisionModel.stillPicked(picked, showing, focus?.id)
        showing = focus?.id
    }
    if (focus != null) LaunchedEffect(focus.id, focus.news != null, done) { session.backSeen(focus) }
    val place = remember(space) { Place() }
    val gone = place.now(session, waiting, focus, picked)
    val last = held.lastOrNull { it.decision.space == space }
    val undo = remember(space) { UndoStood() }
    if (last != null) SideEffect { undo.stands(last) }
    if (gone != null || focus != null || last != null) Box(Modifier.fillMaxWidth().keeping(place, last)) {
        if (gone != null) Receipt(gone, session, host)
        else if (focus != null) key(focus.id) { OpenCard(focus, now, host, onQuestion, onSession, room = room, modifier = Modifier.heightIn(max = room).onSizeChanged { place.high = it.height }, showSpace = false, answers = !WindowInsets.isImeVisible || room > 300.dp) }
    }
    // Under the card, so the next one stands where this one stood and its answers stay under the thumb.
    val missed = waiting.lastOrNull { (it.error != null || done?.lost == true && it.id == done.decision.id) && it.id != focus?.id }
    val later = DecisionsApi.waitingAnswers(session.answersWaiting.collectAsStateWithLifecycle().value, space)
    val doneWaits = done?.let { a -> later.firstOrNull { it.target == a.decision.id } }
    val sent = last == null && missed == null && done != null && waiting.none { it.id == done.decision.id }
    if (last != null) HeldLine(last) {
        session.takeBack()?.let {
            feel(Feel.Back)
            picked = it.decision.id
            if (it.typed) host.wordsBack(it.decision)
        }
    } else if (missed != null) WrongLine(missed) {
        picked = missed.id
        onTop()
    } else if (done?.asked == true && rest.any { it.id == done.decision.id }) AskedLine(rest.first { it.id == done.decision.id }, done) {
        picked = done.decision.id
        onTop()
    } else if (sent) SentLine(done!!, DecisionModel.went(done, decisions), rules.firstOrNull { it.id == done.decision.id }, session, doneWaits, host, undo) {
        picked = it
        onTop()
    }
    reply()
    if (rest.isNotEmpty()) SectionLabel("${rest.size} more waiting")
    rest.forEach { d ->
        key(d.id) {
            WaitingRow(d, now, showSpace = false) {
                picked = d.id
                onTop()
            }
        }
    }
    (if (sent && LocalDensity.current.fontScale <= 1.3f) later - setOfNotNull(doneWaits) else later).forEach { w ->
        key(w.target) {
            WaitsRow(w, host) {
                picked = it
                onTop()
            }
        }
    }
    val unsent = session.unsent.collectAsStateWithLifecycle().value
    (if (sent) unsent - setOfNotNull(AnswerLineModel.unsentOf(done, unsent)) else unsent).filter { it.space.equals(space, ignoreCase = true) }.forEach { key("u" + it.line) { UnsentRow(it, session) } }
    decisions.filter { d -> !d.yours && d.id != done?.decision?.id && held.none { it.decision.id == d.id } && later.none { it.target == d.id } }.forEach { DecisionDone(it) }
    if (onHold.isNotEmpty()) SectionLabel(DecisionModel.holdLabel(onHold.size))
    onHold.forEach { d -> key(d.id) { HeldRow(d, now, host, onQuestion, onSession, room, showSpace = false) } }
}

/**
 * One on hold: what is asked, why it was held and since when, all quiet, for
 * nothing here needs the user now. A tap opens its card under it (it can be
 * answered while held).
 */
@Composable
private fun HeldRow(d: Decision, now: Long, host: DecisionHost, onQuestion: (String) -> Unit, onSession: (String) -> Unit, room: Dp, showSpace: Boolean = true) {
    var open by rememberSaveable(d.id) { mutableStateOf(false) }
    val head = remember(d) { FaceModel.row(d) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card)
                .clickable(role = Role.Button, onClickLabel = if (open) "Close it" else "Open it") { open = !open }
                .heightIn(min = 56.dp).padding(start = 16.dp, end = 16.dp, top = 11.dp, bottom = if (DecisionModel.unholdable(d)) 0.dp else 11.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(head, style = MaterialTheme.typography.bodyLarge, color = tc.muted, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            DecisionModel.holdReason(d)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = tc.text) }
            Text(listOfNotNull(d.space.trim().takeIf { showSpace && it.isNotEmpty() }, DecisionModel.holdLine(d)).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (DecisionModel.unholdable(d)) TextButton(onClick = { host.unhold(d) }, modifier = Modifier.heightIn(min = 48.dp).offset(x = (-12).dp)) { Text("Back to waiting", color = tc.text, fontWeight = FontWeight.SemiBold) }
        }
        if (open) OpenCard(d, now, host, onQuestion, onSession, room = room, modifier = Modifier.heightIn(max = room), showSpace = showSpace)
    }
}

/** Away this long, the queue starts from its head again. */
private const val AWAY_MS = 5 * 60_000L

/** One that waits: what is asked, where from and since when. A tap opens it. */
@Composable
private fun WaitingRow(d: Decision, now: Long, showSpace: Boolean = true, onClick: () -> Unit) {
    val head = remember(d) { FaceModel.row(d) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card).clickable(role = Role.Button, onClickLabel = "Open it", onClick = onClick)
            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(head, style = MaterialTheme.typography.bodyLarge, color = tc.text, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        // The user asked something on it: that the answer is there, or that none will come, is what they look for.
        if (d.news != null) Text(AnswerLineModel.ANSWERED, style = MaterialTheme.typography.bodySmall, color = tc.live, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        else if (d.askedBack.any { it.nobody }) Text(AnswerLineModel.NOBODY, style = MaterialTheme.typography.bodySmall, color = tc.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        else Text(FaceModel.line(d, now, showSpace), style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The last exchange with the main tower, what was just sent from here included. */
@Composable
private fun rememberExchange(session: TowerSession): ReplyModel.Exchange? {
    val thread by session.thread.collectAsStateWithLifecycle()
    val threadOn by session.threadSupported.collectAsStateWithLifecycle()
    val history by session.history.collectAsStateWithLifecycle()
    val tell by session.tell.collectAsStateWithLifecycle()
    val pending by LocalContext.current.tower.composer.pending.collectAsStateWithLifecycle()
    val sent = pending.lastOrNull { it.space == null }
    val last = if (threadOn == true) ReplyModel.last(thread, null, receipts = tell == "results") else ReplyModel.lastOf(history)
    return if (sent != null && (last == null || last.askedAt < sent.atMs - 10_000)) ReplyModel.Exchange(sent.text, sent.atMs, null, sent.atMs) else last
}

/** The tower's last reply in one line; a tap opens it where it is, above the card. */
@Composable
private fun ReplySlot(session: TowerSession, onChat: () -> Unit, modifier: Modifier = Modifier, /** Since when a line with something to press wants the same place (an answer that didn't go in, one with Undo, a question asked); 0 = none. */ wrongAt: Long = 0, /** Room for one line. */ short: Boolean = false, /** Only what a command just did, while it can be undone. */ onlyUndo: Boolean = false, /** In its place while there is no reply. */ otherwise: @Composable () -> Unit = {}) {
    var open by rememberSaveable { mutableLongStateOf(0L) }
    var closedAt by rememberSaveable { mutableLongStateOf(0L) }
    val x = rememberExchange(session)
    val now = rememberNow(x != null)
    val acts by session.acts.collectAsStateWithLifecycle()
    val act = x?.act?.let { acts[it.id] ?: it }
    val taking = act?.let { rememberActUndo(it, session) }
    var fresh by remember(act?.id) { mutableStateOf(act != null && ReplyModel.newAct(x.at, System.currentTimeMillis()) > 0) }
    LaunchedEffect(act?.id) {
        if (x != null) delay(ReplyModel.newAct(x.at, System.currentTimeMillis()))
        fresh = false
    }
    if (x == null || !ReplyModel.shows(x, closedAt, now) || !ReplyModel.first(x, wrongAt) || onlyUndo && !(act?.undoable == true && (fresh || taking?.open == true))) return otherwise()
    // Read whole in the conversation: here it would have two lines, and take the card's question away.
    if (act != null && taking != null && short) return ActLine(act, taking, onRead = onChat)
    if (open == x.askedAt && open != 0L || act != null) {
        Box(modifier.clip(RoundedCornerShape(22.dp)).nestedScroll(TextScroll).verticalScroll(rememberScrollState())) { ReplyCard(session, space = null, onChat = onChat, onClosed = { closedAt = System.currentTimeMillis() }) }
        return
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card).clickable(role = Role.Button, onClickLabel = "Read the whole reply") { open = x.askedAt.coerceAtLeast(1) }
            .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OrbGlyph(Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            x.reply?.let(FaceModel::replyLine) ?: "On it: ${x.asked.orEmpty()}",
            style = MaterialTheme.typography.bodyMedium, color = if (x.reply == null) tc.muted else tc.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}
