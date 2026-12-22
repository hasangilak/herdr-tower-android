package dev.herdertower.phone.ui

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.launch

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
    // Before the tower's first word an empty queue means nothing.
    val quiet by session.decisionsSupported.collectAsStateWithLifecycle()
    val read = quiet != null
    val rules by session.ruleOffers.collectAsStateWithLifecycle()
    val waiting = decisions.filter { d -> d.yours && held.none { it.decision.id == d.id } }
    // One that didn't go in comes back to the front, and says why.
    val wrong = waiting.lastOrNull { it.error != null }?.id
    LaunchedEffect(wrong) {
        if (wrong != null) {
            // Unless a notification just opened another one.
            if (open == null) picked = wrong
            feel(Feel.Wrong)
        }
    }
    val answered by session.answeredHere.collectAsStateWithLifecycle()
    val done = answered?.takeIf { it.atMs >= cameAt }
    val busy = decisions.filter { d -> (d.state == "answering" || d.state == "answered") && d.id != done?.decision?.id && held.none { it.decision.id == d.id } }
    val focus = DecisionModel.focus(waiting, picked, showing).first
    val rest = waiting.filter { it.id != focus?.id }
    LaunchedEffect(focus?.id, picked) {
        val before = showing
        showing = focus?.id
        if (focus == null || before == focus.id) return@LaunchedEffect
        // Also one that comes into an empty queue: its answers stand exactly where the last ones stood.
        host.tookPlace(focus.id)
        if (before == null) return@LaunchedEffect
        if (picked == focus.id) list.animateScrollToItem(0) else if (list.canScrollBackward) list.scrollToItem(0)
    }

    Column(Modifier.fillMaxSize()) {
        SlimBar(if (read || waiting.isNotEmpty()) FaceModel.title(waiting.size) else "Your queue", waiting.isNotEmpty(), MissionsApi.working(missions).takeIf { it > 0 }?.let { "$it working" }.orEmpty())
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val view = maxHeight
            val typing = WindowInsets.isImeVisible
            // The next ones show their label under the card where there is room for it: the count at the top says it anyway.
            // Kept free also while none waits: the answers must not move when one comes or goes.
            val peek = if (view < 460.dp) 0.dp else 26.dp
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "now") {
                    Column(Modifier.fillParentMaxHeight(((view - peek - if (peek > 0.dp) 16.dp else 8.dp) / view).coerceIn(0.1f, 1f)), verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom)) {
                        // A lost connection is a line at the top; only what the user has to do something about stands here.
                        if (LinkModel.connectionNotice(link)?.action == NoticeAction.Repair || rememberLocalNetwork { }.needed) ConnectionNotice(link, session, onRepair)
                        val last = held.lastOrNull()
                        // Little room, or large letters: one line above the card at a time, so the question under it stays whole.
                        val tight = view < 460.dp || LocalDensity.current.fontScale > 1.3f
                        // A lost connection has its line at the top already; and in large letters what can go wrong needs the room more than a reply does.
                        val risky = LocalDensity.current.fontScale > 1.3f && focus?.let(FaceModel::warning) != null
                        if (!tight || (last == null && LocalLinkSays.current == null && !risky)) ReplySlot(session, onChat, Modifier.heightIn(max = view * if (tight) 0.3f else 0.45f))
                        if (last != null) HeldLine(last) {
                            session.takeBack()?.let {
                                feel(Feel.Back)
                                picked = it.decision.id
                                if (it.typed) host.words = it.decision
                            }
                        } else if (done != null && waiting.none { it.id == done.decision.id }) SentLine(done, DecisionModel.went(done, decisions), rules.firstOrNull { it.id == done.decision.id }, session)
                        // By its own key: what was unfolded in one card isn't unfolded in the next.
                        if (focus != null) key(focus.id) {
                            OpenCard(focus, now, host, onQuestion, onSession, room = view, modifier = Modifier.weight(1f, fill = false), answers = !typing || view > 300.dp)
                        } else {
                            Text(
                                if (read) "The next one shows here." else if (reach) "Reading your queue…" else "Your queue shows here when the Mac can be reached.",
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 24.dp), style = MaterialTheme.typography.bodyLarge, color = tc.muted,
                            )
                        }
                    }
                }
                if (rest.isNotEmpty()) {
                    item(key = "more") { SectionLabel("${rest.size} more waiting") }
                    items(rest, key = { "r" + it.id }) { d -> WaitingRow(d, now) { picked = d.id } }
                }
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
            picked = wrong
            feel(Feel.Wrong)
        }
    }
    val focus = DecisionModel.focus(waiting, picked, showing).first
    val rest = waiting.filter { it.id != focus?.id }
    LaunchedEffect(focus?.id) {
        val before = showing
        showing = focus?.id
        if (focus != null && before != focus.id) host.tookPlace(focus.id)
    }
    if (focus != null) key(focus.id) { OpenCard(focus, now, host, onQuestion, onSession, room = room, modifier = Modifier.heightIn(max = room), showSpace = false, answers = !WindowInsets.isImeVisible || room > 300.dp) }
    // Under the card, so the next one stands where this one stood and its answers stay under the thumb.
    val last = held.lastOrNull { it.decision.space == space }
    if (last != null) HeldLine(last) {
        session.takeBack()?.let {
            feel(Feel.Back)
            picked = it.decision.id
            if (it.typed) host.words = it.decision
        }
    } else if (done != null && waiting.none { it.id == done.decision.id }) SentLine(done, DecisionModel.went(done, decisions), rules.firstOrNull { it.id == done.decision.id }, session)
    if (rest.isNotEmpty()) SectionLabel("${rest.size} more waiting")
    rest.forEach { d ->
        key(d.id) {
            WaitingRow(d, now, showSpace = false) {
                picked = d.id
                onTop()
            }
        }
    }
    decisions.filter { d -> !d.yours && d.id != done?.decision?.id && held.none { it.decision.id == d.id } }.forEach { DecisionDone(it) }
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
        Text(FaceModel.line(d, now, showSpace), style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
private fun ReplySlot(session: TowerSession, onChat: () -> Unit, modifier: Modifier = Modifier) {
    var open by rememberSaveable { mutableLongStateOf(0L) }
    var closedAt by rememberSaveable { mutableLongStateOf(0L) }
    val x = rememberExchange(session)
    val now = rememberNow(x != null)
    if (x == null || !ReplyModel.shows(x, closedAt, now)) return
    if (open == x.askedAt && open != 0L || x.act != null) {
        Box(modifier.clip(RoundedCornerShape(22.dp)).verticalScroll(rememberScrollState())) { ReplyCard(session, space = null, onChat = onChat, onClosed = { closedAt = System.currentTimeMillis() }) }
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
