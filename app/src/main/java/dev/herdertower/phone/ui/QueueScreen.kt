package dev.herdertower.phone.ui

import dev.herdertower.phone.api.DecisionsApi
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.herdertower.phone.api.ChatMessage
import dev.herdertower.phone.api.HistoryEntry
import dev.herdertower.phone.api.MissionsApi
import dev.herdertower.phone.api.Work
import dev.herdertower.phone.data.Link
import dev.herdertower.phone.data.TowerSession
import dev.herdertower.phone.tower
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Your queue: where the app opens. One decision open with large answers,
 * the others waiting behind it in the tower's order; above them the reply
 * to what you last said or typed. Nothing else is here.
 */
@Composable
fun QueueScreen(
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
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { leftAt = System.currentTimeMillis() }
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
    val current by session.queueCurrent.collectAsStateWithLifecycle()
    val readAt by session.queueAt.collectAsStateWithLifecycle()
    val waiting = decisions.filter { it.yours }
    val answered by session.answeredHere.collectAsStateWithLifecycle()
    val done = answered?.takeIf { it.atMs >= cameAt }
    val later = DecisionsApi.waitingAnswers(session.answersWaiting.collectAsStateWithLifecycle().value)
    val busy = decisions.filter { d -> (d.state == "answering" || d.state == "answered") && d.id != done?.decision?.id && later.none { it.target == d.id } }
    val unsent by session.unsent.collectAsStateWithLifecycle()
    val (focus, tag) = DecisionModel.focus(waiting, picked, showing)
    val rest = waiting.filter { it.id != focus?.id }
    val (need, line) = DecisionModel.status(waiting.size, MissionsApi.working(missions), reach, current)
    LaunchedEffect(focus?.id, picked) {
        val before = showing
        showing = focus?.id
        if (focus == null) return@LaunchedEffect
        // A decision opened from further down (or from its notification) is brought into view; the one after an answer is read from its top.
        // (0 is the notices and the reply above them: a long one would leave the card off the screen.)
        if (picked == focus.id && before != focus.id) list.animateScrollToItem(1)
        else if (before != null && before != focus.id && list.canScrollBackward) list.scrollToItem(1)
    }
    var stood by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(focus?.id) {
        picked = DecisionModel.stillPicked(picked, stood, focus?.id)
        stood = focus?.id
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("Your queue", line, strong = need)
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 0.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // One item for both: when neither shows, nothing is left of them (no gap above the first card).
            item(key = "head") {
                Column(Modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ConnectionNotice(link, session, onRepair)
                    ReplyCard(session, space = null, onChat = onChat)
                    RuleOffers(session)
                }
            }
            if (done != null && later.none { it.target == done.decision.id }) item(key = "done") { AnsweredRow(done, DecisionModel.went(done, decisions), told = done.asked && decisions.any { it.id == done.decision.id && it.news != null }, onOpen = if (rest.any { it.id == done.decision.id }) ({ picked = done.decision.id }) else null) }
            // By its own key: what was unfolded in one card isn't unfolded in the next.
            if (focus != null) item(key = "o" + focus.id) {
                DecisionCard(focus, now, host, onQuestion, onSession, tag = tag)
            }
            // Answered elsewhere, or by the tower: under the open card, which they'd push down and pull up again.
            items(busy, key = { "b" + it.id }) { DecisionDone(it) }
            items(later, key = { "w" + it.target }) { w -> WaitsRow(w, host) { picked = it } }
            items(unsent, key = { "u" + it.id }) { UnsentRow(it, session) }
            if (waiting.isEmpty() && busy.isEmpty()) item(key = "empty") {
                EmptyBox(if (current) "Nothing needs you." else if (readAt > 0) "Can't tell right now. Nothing waited at ${dayClock(readAt)}." else "Can't tell right now: your queue wasn't read yet.")
            }
            if (rest.isNotEmpty()) {
                item(key = "more") { SectionLabel("${rest.size} more waiting") }
                // By space, with a count, when they come from more than one; in the queue's order within each.
                DecisionModel.bySpace(rest).forEach { (space, group) ->
                    val grouped = space.isNotEmpty() || group.size < rest.size
                    if (grouped) item(key = "s:$space") { SpaceHead(space, group.size) }
                    items(group, key = { "r" + it.id }) { d -> DecisionRow(d, now, onClick = { picked = d.id }, withSpace = !grouped) }
                }
            }
            // On hold: still open and still the user's, but off the queue and every count, until it changes.
            if (onHold.isNotEmpty()) {
                item(key = "held") {
                    TextButton(onClick = { heldOpen = !heldOpen }, modifier = Modifier.heightIn(min = 44.dp)) {
                        Text(DecisionModel.holdLabel(onHold.size) + if (heldOpen) "  ▴" else "  ▾", color = tc.muted)
                    }
                }
                if (heldOpen) items(onHold, key = { "h" + it.id }) { d -> HeldCard(d, now, host, onQuestion, onSession) }
            }
        }
    }
    host.Dialogs()
}

/** Away this long, the queue starts from its head again. */
private const val AWAY_MS = 5 * 60_000L

/** The clock for "2 min": moving once every half minute while something shows a wait. */
@Composable
fun rememberNow(ticking: Boolean): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(ticking) {
        while (ticking) {
            now = System.currentTimeMillis()
            delay(30_000)
        }
    }
    return now
}

/** The last thing said to a tower and what it answered, for the card above the queue (or a space's own). */
object ReplyModel {
    data class Exchange(
        /** What the user said or typed; null when the tower spoke first (a receipt). */
        val asked: String?,
        val askedAt: Long,
        /** The tower's answer, or null while it works on one. */
        val reply: String?,
        val at: Long,
        /** What the tower opened for it without asking (a command's receipt), with what it assumed. */
        val act: dev.herdertower.phone.api.Act? = null,
    )

    private fun scoped(m: ChatMessage, space: String?) = if (space == null) dev.herdertower.phone.api.ChatApi.inMain(m) else dev.herdertower.phone.api.ChatApi.inSpace(m, space)

    /**
     * The latest exchange with the main tower ([space] null) or with a
     * space's own: the last thing the user said and the tower's first words
     * after it (its reply). What the tower says by itself is not shown,
     * unless it sends [receipts] (its level is "results", or the space is
     * followed): then its latest such line is, alone, as the receipt it is.
     * A tower that still tells everything would otherwise fill the queue
     * with its reports.
     */
    fun last(thread: List<ChatMessage>, space: String?, receipts: Boolean = false): Exchange? {
        val i = thread.indexOfLast { it.mine && scoped(it, space) }
        val mine = thread.getOrNull(i)
        // The thread is in the tower's order: what comes after is later.
        val after = thread.drop(i + 1).filter { it.fromTower && scoped(it, space) }
        // A command's act comes right after it, then the tower's own words.
        val act = if (mine != null) after.firstOrNull { it.kind == "act" } else null
        val told = after.filter { it.kind != "act" }
        val reply = if (mine != null) told.firstOrNull() else null
        val receipt = if (receipts) told.lastOrNull()?.takeIf { it !== reply } else null
        return when {
            receipt != null -> Exchange(null, 0, receipt.text, receipt.at)
            mine != null -> Exchange(words(mine.text, space), mine.at, reply?.text, maxOf(reply?.at ?: mine.at, act?.at ?: 0), act?.act)
            else -> null
        }
    }

    /** The same from the history, for a tower without the thread (it has no spaces of its own, and no receipts either). */
    fun lastOf(history: List<HistoryEntry>): Exchange? {
        val i = history.indexOfLast { it.kind == "request" }
        if (i < 0) return null
        val mine = history[i]
        val said = history.drop(i + 1).firstOrNull { it.kind == "answer" }
        return Exchange(words(mine.text), mine.at, said?.text, said?.at ?: mine.at)
    }

    /** A long reply, cut for the card at a word: the whole of it is in the conversation. */
    fun brief(text: String, max: Int = BRIEF): String {
        if (text.length <= max) return text
        val cut = text.take(max)
        val at = cut.lastIndexOfAny(charArrayOf(' ', '\n'))
        return (if (at > max * 2 / 3) cut.take(at) else cut).trimEnd().trimEnd(',', ';', ':') + "…"
    }

    private fun words(text: String, space: String? = null) = if (space != null) dev.herdertower.phone.api.ChatApi.bare(text, space) else text.removePrefix("[voice] ")

    /** Whether the card shows: not closed since, and fresh (an old reply is in the conversation, not on the queue). */
    fun shows(x: Exchange?, closedAt: Long, now: Long, freshMs: Long = FRESH_MS): Boolean =
        x != null && x.at > closedAt && now - x.at < freshMs

    /** Whether it has the one line there is room for, over a line with something to press, there since [wrongAt] (0 = none): the newer of the two. */
    fun first(x: Exchange, wrongAt: Long): Boolean = x.at >= wrongAt

    /** "You, to the main tower", "You, to the sandbox tower". */
    fun who(space: String?): String = if (space == null) "You, to the main tower" else "You, to the $space tower"

    /** How much longer (ms) what a command did at [at] is said over a card with a warning, where they don't both fit: long enough to see it and take it back. */
    fun newAct(at: Long, now: Long): Long = (at + NEW_ACT_MS - now).coerceIn(0, NEW_ACT_MS)

    const val NEW_ACT_MS = 20_000L

    /** How long a reply stays on the queue; after that the queue is the queue again, and the reply is in the conversation. */
    const val FRESH_MS = 10 * 60_000L
    /** About what a card holds without pushing the first decision off the screen. */
    const val BRIEF = 360
}

/**
 * The reply to what you last said or typed here: your words, then the
 * tower's answer (or what it is doing about it). It goes when you close it
 * or after a while; the whole conversation is one tap away.
 */
@Composable
fun ReplyCard(
    session: TowerSession, space: String?, onChat: () -> Unit, modifier: Modifier = Modifier,
    /** The space is followed: its results reach the user as they land, whatever the tower's level. */
    followed: Boolean = false,
    /** Closed by the user, for a caller that keeps that itself. */
    onClosed: () -> Unit = {},
) {
    val mainThread by session.thread.collectAsStateWithLifecycle()
    val spaceChats by session.spaceChats.collectAsStateWithLifecycle()
    // A space's own conversation is read when its view opens; the main one is always there.
    LaunchedEffect(space) { if (space != null) session.loadSpaceChat(space) }
    val thread = if (space == null) mainThread else spaceChats[space].orEmpty()
    val threadOn by session.threadSupported.collectAsStateWithLifecycle()
    val history by session.history.collectAsStateWithLifecycle()
    val state by session.state.collectAsStateWithLifecycle()
    val link by session.link.collectAsStateWithLifecycle()
    val pending by LocalContext.current.tower.composer.pending.collectAsStateWithLifecycle()
    val tell by session.tell.collectAsStateWithLifecycle()
    val acts by session.acts.collectAsStateWithLifecycle()
    var closedAt by rememberSaveable(space) { mutableStateOf(0L) }
    val sent = pending.lastOrNull { it.space == space }
    val exchange = if (threadOn == true) ReplyModel.last(thread, space, receipts = tell == "results" || followed) else if (space == null) ReplyModel.lastOf(history) else null
    // Just sent from here, and not back from the tower yet: shown as on its way.
    val shown = if (sent != null && (exchange == null || exchange.askedAt < sent.atMs - 10_000)) ReplyModel.Exchange(sent.text, sent.atMs, null, sent.atMs) else exchange
    val busy = shown != null && shown.reply == null
    val now = rememberNow(shown != null)
    if (!ReplyModel.shows(shown, closedAt, now) || shown == null) return
    // The main tower's working line; a space's own tower doesn't say what it does.
    val work: Work? = state?.work?.takeIf { space == null && busy && link is Link.Live && now - it.sinceMs < 30 * 60_000 }
    val saying = state?.takeIf { work != null && it.said.isNotBlank() && it.saidMs >= work.sinceMs }?.said
    // The working line counts its seconds.
    var tick by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val working = work != null
    LaunchedEffect(working) {
        while (working) {
            tick = System.currentTimeMillis()
            delay(1000)
        }
    }
    Card(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (shown.asked != null) {
                        Text(ReplyModel.who(space), style = MaterialTheme.typography.labelMedium, color = tc.faint)
                        Text(shown.asked, style = MaterialTheme.typography.bodyMedium, color = tc.muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    } else {
                        Text(if (space == null) "The tower" else "The $space tower", style = MaterialTheme.typography.labelMedium, color = tc.faint)
                    }
                }
                Box(
                    Modifier.size(36.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Close this reply") { closedAt = System.currentTimeMillis(); onClosed() }
                        .semantics { contentDescription = "Close this reply" },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.Close, null, Modifier.size(18.dp), tint = tc.muted) }
            }
            // A command's receipt: what was opened, what was assumed, and Undo.
            shown.act?.let { a -> ActCard(acts[a.id] ?: a, session, framed = false) }
            val reply = shown.reply ?: saying
            when {
                shown.act != null && reply == null -> {}
                reply != null -> MarkdownText(ReplyModel.brief(ChatModel.shots(reply).first), tc.text)
                work != null -> WorkingLine(work, tick)
                else -> Text(if (link is Link.Live) "On it…" else "Sent. The Mac is out of reach: the reply shows when it's back.", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
            }
            TextButton(onClick = onChat, modifier = Modifier.heightIn(min = 44.dp)) { Text("The whole conversation", color = tc.muted) }
        }
    }
}
