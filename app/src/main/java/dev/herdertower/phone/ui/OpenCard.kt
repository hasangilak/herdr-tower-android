package dev.herdertower.phone.ui

import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.delay
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.herdertower.phone.data.DecisionNotices
import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionPr
import dev.herdertower.phone.api.MergesApi
import dev.herdertower.phone.api.Pr

/** Less room than this for the card: a small phone, or the keyboard. */
private val SHORT = 460.dp

/** The empty room under a card's last line of words. */
private val UNDER_WORDS = 10.dp

/** What the button beside "Something else…" can say: it is as wide as the widest of them ([SteadyModel.word]), whatever it says now. */
private val SMALL_WORDS = listOf("Details ▾", "New details ▾", "New answers ▾", "This changed ▾")
private val BIG_WORDS = listOf("Details ▾", "Answer ▾")

/** One answer of the open card. The [pick] is first and the only filled one; [why] stands under its words. */
private class Answer(val label: String, val pick: Boolean = false, val why: String = "", val enabled: Boolean = true, val busy: Boolean = false, val said: String? = null, /** Its line is never cut. */ val whole: Boolean = false, /** What it was called first: a line of its own above [why], never cut. */ val first: String = "", /** What it sends beyond its words: never cut either. */ val sends: String? = null, val act: (Long) -> Unit)

/** A command longer than this is cut on the card's face (it scrolls there), whole in Details. */
private const val COMMAND_LINES = 12

/**
 * The decision that is open now, one layout for every kind: where it is from,
 * what is asked, what it is about, the answers, and Details (closed) for the
 * rest. The answers stand at its bottom edge and never scroll away: the words
 * scroll above them, so the thumb finds them in the same place on every card.
 * Give it a bounded height; it takes what it needs of it.
 */
@Composable
fun OpenCard(
    d: Decision,
    now: Long,
    host: DecisionHost,
    onQuestion: (String) -> Unit,
    onSession: (String) -> Unit,
    /** The height of the space it stands in: its answers take most of that, never all. */
    room: Dp,
    modifier: Modifier = Modifier,
    /** The height it has while lines stand above it: its answers are laid out for that, so they stay where they are when one comes or goes. */
    least: Dp = Dp.Infinity,
    showSpace: Boolean = true,
    /** While the user types to the tower on a small screen there is no room for both: its words stay, its answers wait. */
    answers: Boolean = true,
) {
    val known by host.prs.collectAsStateWithLifecycle()
    val sets by host.questions.collectAsStateWithLifecycle()
    val steady = rememberSteady(d, DecisionModel.blockedSet(d, sets))
    var notSent by remember(d.id) { mutableStateOf<Pair<String, Long>?>(null) }
    val big = LocalDensity.current.fontScale > 1.3f
    LaunchedEffect(notSent) {
        if (notSent == null) return@LaunchedEffect
        // Shorter where it lies over the question.
        delay(if (big) 2_500 else 4_000)
        notSent = null
    }
    CompositionLocalProvider(
        LocalAsks provides SteadyModel.asks(steady.shown, known, steady.set?.id),
        LocalNotSent provides { notSent = it to android.os.SystemClock.uptimeMillis() },
    ) { FaceOf(steady, now, host, onQuestion, onSession, room, least, modifier, showSpace, answers, notSent?.first) }
}

@Composable
private fun FaceOf(
    steady: Steady,
    now: Long,
    host: DecisionHost,
    onQuestion: (String) -> Unit,
    onSession: (String) -> Unit,
    room: Dp,
    least: Dp,
    modifier: Modifier,
    showSpace: Boolean,
    answers: Boolean,
    /** Why the last press didn't count, for a moment. */
    notSent: String?,
) {
    val d = steady.shown
    val blocked = steady.set
    val say = LocalNotSent.current
    // The answer to the user's question is among what came since.
    val answered = steady.answer
    val known by host.prs.collectAsStateWithLifecycle()
    val towerState by host.state.collectAsStateWithLifecycle()
    val chain = if (d.kind == "merge") remember(towerState?.merges, d.id) { MergesApi.of(MergesApi.parse(towerState?.merges), d.id) } else null
    val face = remember(d) { FaceModel.face(d) }
    val warning = FaceModel.warning(d, LocalImpact.current)
    var warned by remember(d.id, warning == null) { mutableIntStateOf(0) }
    val headLines = FaceModel.headLines(d, face.head, warning != null)
    var open by rememberSaveable(d.id) { mutableStateOf(false) }
    var headCut by remember(d.id) { mutableStateOf(false) }
    var aboutCut by remember(d.id) { mutableStateOf(false) }
    val words = rememberScrollState()
    // Not before it is measured: a card that has just come up would say "More to read" for a moment whatever it holds.
    // Nor for the empty room under the last line alone.
    val goesOn = words.maxValue != Int.MAX_VALUE && words.maxValue - words.value > with(LocalDensity.current) { UNDER_WORDS.roundToPx() }
    // Details open under what is read already: they come into view, the headline stays reachable above.
    var detailsAt by remember(d.id) { mutableIntStateOf(0) }
    // Opened for what came late: that can be the summary, so it reads on right under the question.
    var headEnds by remember(d.id) { mutableIntStateOf(0) }
    var late by remember(d.id) { mutableIntStateOf(0) }
    // Another question came: that is read first.
    var other by remember(d.id) { mutableStateOf(false) }
    LaunchedEffect(open, late) {
        if (late > 0) words.animateScrollTo(if (other) 0 else headEnds) else if (open && detailsAt > 0) words.animateScrollTo(detailsAt) else if (!open) words.animateScrollTo(0)
    }
    val showLate = {
        // What the user asked stands on the face, not in the details, and so do other answers.
        val told = answered || steady.nobody
        val read = steady.words && !told
        other = steady.news == SteadyModel.News.Changed
        steady.showAll()
        if (read || told) late++
        if (read) open = true
    }
    val big = LocalDensity.current.fontScale > 1.3f
    // A short screen: a smaller headline and a reason of one line, so a line or two of what it is about still show above the answers.
    val short = room < SHORT
    val shape = RoundedCornerShape(22.dp)
    val longHead = MaterialTheme.typography.titleMedium.copy(lineHeight = 21.sp)
    val bigHead = MaterialTheme.typography.titleLarge.let { if (short) it.copy(fontSize = 19.sp, lineHeight = 23.sp) else it.copy(lineHeight = 27.sp) }.copy(fontWeight = FontWeight.SemiBold)
    val lineStyle = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        // On its side the phone has width and no height: the words left, the answers right, both always in view.
        val sideways = maxWidth > 480.dp && room < 360.dp
        // How far down the question reaches: that much always stays above the answers. Measured before it is drawn, or they would stand
        // somewhere else in the first moment; then as it is.
        val wide = with(density) { (maxWidth - 32.dp).roundToPx().coerceAtLeast(1) }
        // One that is shown whole and takes more than three lines is in smaller letters, or a small screen has no room for its answers.
        val headStyle = remember(face.head, headLines, wide, bigHead, density) {
            if (headLines > 3 && measurer.measure(face.head, bigHead, constraints = Constraints(maxWidth = wide)).lineCount > 3) bigHead.copy(fontSize = longHead.fontSize, lineHeight = longHead.lineHeight, letterSpacing = longHead.letterSpacing) else bigHead
        }
        var asked by remember(d.id, maxWidth, headStyle, density) {
            val line = measurer.measure("M", lineStyle, maxLines = 1).size.height
            mutableIntStateOf(with(density) { maxOf(line, MENU.roundToPx()) + 6.dp.roundToPx() } + measurer.measure(face.head, headStyle, TextOverflow.Ellipsis, maxLines = headLines, constraints = Constraints(maxWidth = wide)).size.height)
        }
        val most = with(density) { FaceModel.answersMost(maxHeight.value - warned.toDp().value, room.value, asked.toDp().value, big, least.value - warned.toDp().value) }.dp
        val frame = Modifier.fillMaxWidth().clip(shape).background(tc.card.copy(alpha = (tc.card.alpha * 1.7f).coerceAtMost(1f)))
            .border(1.5.dp, tc.decisionInk.copy(alpha = 0.55f), shape)
        val says: @Composable (Modifier) -> Unit = { place ->
            Column(
                place.padding(top = 6.dp).nestedScroll(TextScroll).verticalScroll(words).padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = UNDER_WORDS),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        listOfNotNull(FaceModel.line(d, now, showSpace).ifEmpty { null }, if (d.fromHold != null) "back from hold" else null).joinToString(" · "),
                        Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = tc.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    CardMenu(d, host, onQuestion, onSession)
                }
                Text(
                    face.head, Modifier.onPlaced {
                        asked = it.positionInParent().y.toInt() + it.size.height
                        headEnds = asked
                    }.semantics { heading() }, style = headStyle, color = tc.text,
                    maxLines = headLines, overflow = TextOverflow.Ellipsis, onTextLayout = { headCut = it.hasVisualOverflow },
                )
                Exchange(d, onNews = showLate.takeIf { answered || steady.nobody }, nobody = steady.nobody)
                // Whole: what is left out here is what the user didn't know when they answered. Only a very long command is cut, and says so.
                if (d.kind == "merge") CompositionLocalProvider(LocalInText provides true) { MergeFace(d, host, known, onResolve = { pr -> if (steady.takesFor(pr.id)) host.resolve(d, pr) else say?.invoke(SteadyModel.notSent(steady.news)) }) { aboutCut = it } }
                else if (face.summary.isNotEmpty()) Text(
                    face.summary,
                    if (face.code) Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tc.code).padding(10.dp) else Modifier,
                    style = if (face.code) MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.bodyMedium,
                    color = if (face.code) tc.codeText else tc.text, maxLines = if (face.code) COMMAND_LINES else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis, onTextLayout = { aboutCut = it.hasVisualOverflow },
                )
                if (!open && (aboutCut || FaceModel.more(d, face) != null)) Box(
                    Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClickLabel = "Show all of it") { open = true },
                    contentAlignment = Alignment.CenterStart,
                ) { Text(if (face.code) "The command goes on. Show all of it ▾" else "There is more. Show all of it ▾", style = MaterialTheme.typography.bodyMedium, color = tc.accentHi, fontWeight = FontWeight.Medium) }
                d.error?.let { Notice(DecisionModel.notIn(it), Icons.Filled.ErrorOutline) }
                // With the words, not with the answers: those keep their room, and each says itself that it sends more.
                if ((d.open || d.sending) && chain?.running != true) {
                    val canAsk by host.resolveOn.collectAsStateWithLifecycle()
                    SendsRow(d, SendsModel.toRead(d, if (d.kind == "merge") SendsModel.offered(d, known, canAsk, host.resolves) else emptySet(), blocked))
                }
                if (open) Column(Modifier.onPlaced { detailsAt = it.positionInParent().y.toInt() }.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    HorizontalDivider(color = tc.edge)
                    CardDetails(d, face, headCut, aboutCut)
                }
            }
        }
        // Whether the row under the answers is in view: then it says why a press didn't count, and covers neither the question nor an answer.
        val tapsAt = rememberScrollState()
        val under = tapsAt.maxValue == 0 && !big
        val taps: @Composable (Modifier) -> Unit = { place ->
            Column(
                place.verticalScroll(tapsAt).padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = if (short) 0.dp else 4.dp),
                verticalArrangement = Arrangement.spacedBy(if (short) 6.dp else 8.dp),
            ) {
                when {
                    d.state == "answering" -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = tc.live)
                        Spacer(Modifier.width(12.dp))
                        Text("Carrying out your answer…", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
                    }
                    !d.open && !d.sending -> DoneLine(d)
                    chain?.running == true -> ChainBox(chain, onStop = { host.stopChain(chain.id) })
                    else -> {
                        chain?.let { ChainBox(it, onStop = null) }
                        answersOf(steady, host, known, onQuestion) { say?.invoke(SteadyModel.notSent(steady.news)) }.forEach { a -> AnswerButton(a, short, Modifier.alpha(if (d.sending && !a.busy) 0.35f else 1f)) }
                    }
                }
                Box {
                    // Side by side, or under each other where large letters leave no room: a word is never broken in two.
                    var wrapped by remember(d.id) { mutableStateOf(false) }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        val more = moreWords(if (d.sending) d.copy(state = "open") else d, host, onQuestion)
                        // It stays while the answer is sent: without it the row could be a line less high, and the answers would move.
                        if (more != null && (d.open || d.sending)) TextButton(onClick = more.second, enabled = d.open, modifier = Modifier.heightIn(min = 48.dp).alpha(if (d.open) 1f else 0.35f)) { Text(more.first, color = tc.text, fontWeight = FontWeight.Medium, maxLines = 1) }
                        else Spacer(Modifier.width(1.dp))
                        TextButton(onClick = {
                            if (steady.more) showLate() else {
                                late = 0
                                open = !open
                            }
                        }, modifier = Modifier.heightIn(min = 48.dp).onPlaced { wrapped = it.positionInParent().y > 0f }) {
                            // Words that came late wait here. As wide as its widest word whatever it says: whether the row wraps stays, and nothing above it moves.
                            val strong = FontWeight.SemiBold
                            Box(contentAlignment = if (wrapped) Alignment.CenterStart else Alignment.CenterEnd) {
                                val news = SteadyModel.word(steady.news, answered, big)
                                (if (big) BIG_WORDS else SMALL_WORDS).forEach { Text(it, Modifier.alpha(0f).clearAndSetSemantics {}, fontWeight = strong, maxLines = 1) }
                                Text(news ?: if (open) "Less ▴" else "Details ▾", color = if (news != null) tc.text else tc.muted, fontWeight = if (news != null) strong else null, maxLines = 1)
                            }
                        }
                    }
                    if (notSent != null && under) NotSentWords(notSent, Modifier.matchParentSize(), showLate.takeIf { steady.more && notSent in SteadyModel.NOT_SENT })
                }
            }
        }
        // What can go wrong stands right above the answers and doesn't scroll away with the words.
        val warns: @Composable () -> Unit = {
            if (warning != null) Box(Modifier.fillMaxWidth().onSizeChanged { warned = it.height }.padding(start = 12.dp, end = 12.dp, top = 6.dp)) { Notice(warning, Icons.Filled.Warning, lines = if (short || big) 2 else 3) }
        }
        // Words that go on under the edge say so there: what is cut is never taken for the end.
        val reads: @Composable (Modifier) -> Unit = { place ->
            Box(place) {
                says(Modifier)
                // Over the words where there is no room for it below: it takes none, so nothing moves by it.
                if (notSent != null && !under) NotSentWords(notSent, Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp, vertical = 4.dp), showLate.takeIf { steady.more && notSent in SteadyModel.NOT_SENT })
                else if (goesOn || steady.more && !under) Text(
                    // Short where there is little room: it must not lie on the question itself.
                    // Words that came late are said here too when the row that says it is out of view.
                    if (steady.more && !under) SteadyModel.word(steady.news, answered, true).orEmpty() else if (short || big) "More ↓" else "More to read ↓",
                    Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 4.dp).clip(RoundedCornerShape(10.dp)).background(tc.screen)
                        .then(if (steady.more && !under) Modifier.clickable(role = Role.Button, onClickLabel = if (answered) "Show the answer" else "Show what is new", onClick = showLate).semantics { contentDescription = if (answered) "Your question is answered" else SteadyModel.word(steady.news, false, false).orEmpty().removeSuffix(" ▾") } else Modifier.semantics { contentDescription = "More to read" })
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium, color = tc.screenText,
                )
            }
        }
        if (sideways && answers) Row(frame) {
            reads(Modifier.weight(1f))
            Column(Modifier.weight(1f)) {
                warns()
                taps(Modifier.weight(1f, fill = false))
            }
        } else Column(frame) {
            reads(Modifier.weight(1f, fill = false))
            if (answers) {
                warns()
                // More of the words below: a line says so, where they go under the answers.
                HorizontalDivider(color = if (goesOn || words.canScrollBackward) tc.edge else Color.Transparent)
                taps(Modifier.heightIn(max = most))
            }
        }
    }
}

/** "Something else…": the answer in the user's own words, where one can be; for a merge, a change asked of its session. */
private fun moreWords(d: Decision, host: DecisionHost, onQuestion: (String) -> Unit): Pair<String, () -> Unit>? = when {
    DecisionModel.takesPrWords(d) -> "Ask for a change…" to { host.asking = d }
    DecisionModel.takesWords(d) -> "Something else…" to { if (d.questionId != null) onQuestion(d.questionId) else host.words = d }
    else -> null
}

/** The card's answers in order, the tower's pick first; a merge has one for all its PRs, or its PR's own. */
private fun answersOf(steady: Steady, host: DecisionHost, known: Map<String, Pr>, onQuestion: (String) -> Unit, outOfDate: () -> Unit): List<Answer> = buildList {
    val d = steady.shown
    val blocked = steady.set
    // What sends something goes only while the card still says what is so: the answer by its words, all else by what is asked.
    fun sends(label: String? = null, act: (Long) -> Unit): (Long) -> Unit = { ms -> if (steady.takes(label)) act(ms) else outOfDate() }
    if (d.kind == "merge") {
        val all = if (perPr(d) && !d.legacy) DecisionModel.mergeAllLabel(d, known) else null
        val goes = DecisionModel.goes(d, known)
        when {
            all != null -> add(Answer(all + FaceModel.oneBase(goes), pick = true, why = FaceModel.mergeWhy(goes), whole = true, act = sends { host.mergeAllTapped(d, goes) }))
            goes.size == 1 -> goes.first().let { p ->
                add(Answer("Merge" + (if (d.prs.size > 1) " #${p.number}" else "") + FaceModel.oneBase(goes), pick = true, why = FaceModel.checks(p), act = sends { host.answer(d, d.prs.indexOf(p), it) }))
            }
            // None goes in: what each waits for is on its line above. What its session can do about it is the answer then.
            d.prs.size == 1 -> {
                val pr = known[d.prs.first().key]
                val offer = pr?.let { PrModel.resolveOffer(it, host.resolveOn.value, host.resolves[it.id]) }
                // Merged or closed meanwhile, its card about to go: that is said, not a button that can't be pressed.
                add(Answer(pr?.let(PrModel::closedLine) ?: DecisionModel.leftOutLabel(d, 0, known), enabled = false) {})
                if (pr != null && offer != null) add(Answer(offer, pick = true, why = "Its session does it. It is yours to merge after.", busy = host.resolves[pr.id] is ResolveStep.Asking, act = { if (steady.takesFor(pr.id)) host.resolve(d, pr) else outOfDate() }))
            }
        }
        return@buildList
    }
    if (DecisionModel.answerable(d)) DecisionModel.answerOrder(d).forEach { i ->
        val o = d.options[i]
        add(Answer(o.label, o.pick, if (o.pick) FaceModel.pickWhy(FaceModel.reason(o.why).second) else "", first = FaceModel.reason(o.why).first, sends = SendsModel.line(d, i), busy = d.sending && host.sent == d.id to i, said = if (o.pick) "The tower's pick" else null, act = sends(o.label) { host.answer(d, i, it) }))
    }
    if (blocked != null) {
        val its = DecisionModel.blockedCard(blocked)
        if (its.options.isNotEmpty() && blocked.tabs.size == 1) its.options.forEachIndexed { i, o -> add(Answer(o.label, o.pick, if (o.pick) FaceModel.pickWhy(FaceModel.reason(o.why).second) else "", first = FaceModel.reason(o.why).first, sends = SendsModel.line(its, i), said = if (o.pick) "The tower's pick" else null, act = sends(o.label) { host.answerSet(d, steady.liveSet ?: blocked, o.label, it) })) }
        else add(Answer(if (blocked.tabs.size > 1) "Answer the ${blocked.tabs.size} questions" else "Answer", pick = true) { onQuestion(blocked.id) })
        d.sessions.firstOrNull { it.address == blocked.session }?.let { s -> add(Answer(DecisionModel.showLabel(d, s)) { host.show(s) }) }
    } else when (DecisionModel.fallback(d)) {
        DecisionModel.Fallback.Questions -> add(Answer("Answer the questions", pick = true) { d.questionId?.let(onQuestion) })
        DecisionModel.Fallback.Words -> add(Answer("Answer in my words", pick = true) { host.words = d })
        DecisionModel.Fallback.Show -> d.sessions.filter { it.address.isNotBlank() }.forEachIndexed { i, s -> add(Answer(DecisionModel.showLabel(d, s), pick = i == 0, why = if (i == 0) "It is answered in the session itself." else "") { host.show(s) }) }
        DecisionModel.Fallback.None -> {}
    }
}

/** The room the menu takes in the small line. */
private val MENU = 28.dp

@Composable
private fun AnswerButton(a: Answer, short: Boolean, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(16.dp)
    // An old card (no connection, or the queue not read yet): its answers show and can't be tapped.
    val on = a.enabled && LocalCurrent.current
    val still = rememberStill(listOf(a.label, a.first, a.why, a.sends), on)
    val fg = if (!on) tc.muted else if (a.pick) tc.onDecision else tc.text
    Row(
        modifier.still(still).alpha(if (!on || still.ready()) 1f else WAITS).fillMaxWidth().heightIn(min = 48.dp).clip(shape)
            .then(if (a.pick && on) Modifier.background(tc.decision) else Modifier.background(tc.text.copy(alpha = 0.06f)).border(1.dp, tc.text.copy(alpha = 0.22f), shape))
            .clickable(enabled = on, role = Role.Button, onClickLabel = a.label, onClick = still.tap(a.act))
            .semantics { if (!on) disabled(); a.said?.let { stateDescription = it } }.padding(horizontal = 14.dp, vertical = if (short) 7.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            // A long answer is whole in smaller letters: what is tapped is always read in full.
            Text(a.label, style = if (a.label.length > 60) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge, color = fg, fontWeight = FontWeight.SemiBold)
            if (a.first.isNotEmpty()) Text(a.first, style = MaterialTheme.typography.bodySmall, color = if (a.pick && on) tc.onDecision else tc.muted)
            a.sends?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (a.pick && on) tc.onDecision else tc.muted) }
            if (a.why.isNotBlank()) Text(a.why, style = MaterialTheme.typography.bodySmall, color = if (a.pick && on) tc.onDecision else tc.muted, maxLines = if (a.whole) Int.MAX_VALUE else if (short) 1 else 2, overflow = TextOverflow.Ellipsis)
        }
        if (a.busy) CircularProgressIndicator(Modifier.padding(start = 12.dp).size(20.dp), strokeWidth = 2.dp, color = fg)
    }
}

/** Words that must be read whatever is behind them: red is only its sign, on a dark ground of its own. */
@Composable
private fun Notice(text: String, icon: ImageVector, lines: Int = Int.MAX_VALUE) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(tc.code).border(1.dp, tc.failed, shape).padding(horizontal = 10.dp, vertical = 8.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = tc.failed)
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = tc.codeText, maxLines = lines, overflow = TextOverflow.Ellipsis)
    }
}

/** A merge card's middle: what its PR does and what to mind; with several, a line for each. */
@Composable
private fun MergeFace(d: Decision, host: DecisionHost, known: Map<String, Pr>, onResolve: (Pr) -> Unit, onCut: (Boolean) -> Unit) {
    if (d.prs.size == 1) {
        val p = d.prs.first()
        val f = remember(p) { FaceModel.pr(p) }
        Text(FaceModel.prLine(p), style = MaterialTheme.typography.labelLarge, color = tc.muted)
        if (f.summary.isNotEmpty()) Text(f.summary, style = MaterialTheme.typography.bodyMedium, color = tc.text, onTextLayout = { onCut(it.hasVisualOverflow) })
        // A break stands right above the answers.
        Minds(p, broken = false)
    } else d.prs.forEachIndexed { i, p ->
        val out = DecisionModel.leftOut(d, i, known)
        val gone = known[p.key]?.open == false // merged or closed meanwhile: nothing left to mind, and nothing the user has to do
        val f = remember(p) { FaceModel.pr(p) }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tc.text.copy(alpha = 0.06f))
                .then(if (d.open && (!out || FaceModel.worthALook(known[p.key]))) Modifier.clickable(role = Role.Button, onClickLabel = "Look at #${p.number} alone") { host.merge(p) } else Modifier)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(f.head, style = MaterialTheme.typography.bodyMedium, color = tc.text, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(if (out) FaceModel.heldBack(p, DecisionModel.leftOutLabel(d, i, known), known[p.key]) else FaceModel.prLine(p), style = MaterialTheme.typography.bodySmall, color = if (gone) (if (known[p.key]?.state == "merged") tc.done else tc.muted) else if (out) tc.decisionInk else tc.muted)
            if (!gone) Minds(p)
            // Held back by something its session can do: asked for right here.
            if (out) known[p.key]?.let { pr ->
                val on by host.resolveOn.collectAsStateWithLifecycle()
                PrModel.resolveOffer(pr, on, host.resolves[pr.id])?.let { offer ->
                    val asking = host.resolves[pr.id] is ResolveStep.Asking
                    val still = rememberStill(pr.id, !asking && LocalCurrent.current)
                    TextButton(onClick = still.tap { onResolve(pr) }, enabled = !asking && LocalCurrent.current, modifier = Modifier.still(still).heightIn(min = 48.dp).offset(x = (-12).dp)) {
                        Text(if (asking) "Asking its session…" else offer, color = tc.text, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
    d.notes.lastOrNull()?.let { Text(DecisionModel.noteLine(d, it), style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 2, overflow = TextOverflow.Ellipsis) }
}

/** What to mind before merging [p], a line each: a break for others, else why a person should read it. */
@Composable
private fun Minds(p: DecisionPr, broken: Boolean = true) {
    val breaks = if (LocalImpact.current) p.impact?.let { ImpactModel.breaking(it) }.orEmpty() else emptyList()
    if (broken && breaks.isNotEmpty()) Notice(FaceModel.breaks(breaks.size), Icons.Filled.Warning)
    if (LocalValidation.current) FaceModel.failedCheck(p.validation)?.let { Notice(it, Icons.Filled.Error) }
    // Also under a break, unless the break is all that the review is needed for.
    if (scoreShown(p.score, p.impact)) PrModel.scoreShort(p.score)?.takeIf { it.second }?.let { (line, _) -> Text(line, style = MaterialTheme.typography.bodySmall, color = tc.decisionInk, maxLines = 2, overflow = TextOverflow.Ellipsis) }
}

/**
 * How the card came back, right under the question: what the user asked on it
 * with its answer, or the tower's line while it waits. An answer that comes
 * while the card is open, or that [nobody] got the question, takes the line's
 * own place ([onNews] shows it), so nothing under it moves.
 */
@Composable
private fun Exchange(d: Decision, onNews: (() -> Unit)?, nobody: Boolean) {
    FaceModel.cameBack(d)?.let { line ->
        val style = MaterialTheme.typography.bodyMedium
        if (onNews == null) Text(line, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = style, color = tc.decisionInk)
        else Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClickLabel = if (nobody) "Show why" else "Show the answer", onClick = onNews)) {
            Text(line, Modifier.alpha(0f).clearAndSetSemantics {}, style = style)
            Text(if (nobody) "${AnswerLineModel.NOBODY}. Show why ▾" else "${AnswerLineModel.ANSWERED}. Show it ▾", Modifier.matchParentSize().semantics { liveRegion = LiveRegionMode.Polite }, style = style, color = if (nobody) tc.decisionInk else tc.live, fontWeight = FontWeight.SemiBold, overflow = TextOverflow.Ellipsis)
        }
    }
    FaceModel.shownExchange(d).forEach { Asked(it) }
}

/** A question of the user's on a card, and what it was answered. */
@Composable
private fun Asked(a: AskedBack) = Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Text(DecisionNotices.asked(a), style = MaterialTheme.typography.bodyMedium, color = tc.muted)
    Text(if (a.answered) DecisionNotices.says(a) else if (a.nobody) "It reached nobody." else "No answer yet.", style = MaterialTheme.typography.bodyMedium, color = if (a.answered) tc.text else tc.muted, fontWeight = if (a.answered) FontWeight.Medium else null)
}

/** Everything the face leaves out, in sentences: what was cut there, who asks, why it is the user's, the risk, then the message or command whole. */
@Composable
private fun CardDetails(d: Decision, face: FaceModel.Face, headCut: Boolean, aboutCut: Boolean) {
    DecisionModel.backLine(d)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = tc.decisionInk) }
    if (d.askedBack.size > FaceModel.shownExchange(d).size) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Small("What you asked")
        d.askedBack.sortedBy { it.n }.forEach { Asked(it) }
    }
    // Cut on the face, and not said again by the full message below.
    val rest = if (d.summary.isBlank()) "" else DecisionModel.unshown(d).orEmpty()
    if (headCut && face.head !in rest) Detail("The whole question", face.head)
    if (aboutCut && d.kind != "merge" && !face.code && face.summary !in rest) Detail("What it is about", face.summary)
    if (d.kind != "merge") FaceModel.reasons(d).takeIf { it.isNotEmpty() }?.let { list ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Small("What speaks for each answer")
            list.forEach { (label, why) -> Text(buildAnnotatedString { withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(label) }; append("  $why") }, style = MaterialTheme.typography.bodyMedium, color = tc.text) }
        }
    }
    FaceModel.who(d)?.let { Detail(if (d.sessions.size == 1) "Asked by" else "Asked by, all waiting for it", it) }
    listOfNotNull(FaceModel.why(d), FaceModel.risk(d)).takeIf { it.isNotEmpty() }?.let { Detail("Why it is yours", it.joinToString(" ")) }
    val whole = dev.herdertower.phone.api.PlansApi.isRevisionCard(d)
    if (d.summary.isNotBlank()) DecisionModel.unshown(d)?.let { full ->
        Small(if (DecisionModel.verbatim(d) && !whole) "The command" else if (whole) "What changes" else "The full message")
        DetailBox(d.id, full, true, prose = !DecisionModel.verbatim(d))
    } else (FaceModel.more(d, face) ?: (d.full.takeIf { it.isNotBlank() } ?: DecisionModel.detail(d)).takeIf { aboutCut || whole })?.let { full ->
        Small(if (face.code) "The command" else "The full message")
        DetailBox(d.id, full, true, prose = !DecisionModel.verbatim(d))
    }
    d.prs.forEach { p ->
        val context = LocalContext.current
        val snack = LocalSnack.current
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PrAbout(p, titled = true)
            BreakingBox(p.impact)
            if (scoreShown(p.score, p.impact)) PrModel.scoreShort(p.score)?.let { (line, needs) -> ScoreLine(line, needs) }
            ValidationLine(p.validation)
            QuietImpactLine(p.impact)
            TextButton(onClick = { if (!openPr(context, Pr(repo = p.repo, number = p.number, url = p.url.orEmpty()))) snack("No link for this pull request.") }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Open #${p.number} on GitHub", color = tc.text)
            }
        }
    }
}

@Composable
private fun Small(text: String) = Text(text, style = MaterialTheme.typography.labelMedium, color = tc.muted, fontWeight = FontWeight.SemiBold)

@Composable
private fun Detail(what: String, text: String) = Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Small(what)
    Text(text, style = MaterialTheme.typography.bodyMedium, color = tc.text)
}

/** What can be done with the card besides answering it. */
@Composable
private fun CardMenu(d: Decision, host: DecisionHost, onQuestion: (String) -> Unit, onSession: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    // Meant for the card that stood here a moment ago, it would put another one away.
    val still = rememberStill(d.id, true)
    Box(Modifier.size(MENU), contentAlignment = Alignment.Center) {
        Box(
            Modifier.still(still).requiredSize(48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "More for this decision") { if (still.left() == 0L) menu = true }.semantics { contentDescription = "More for this decision" },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.MoreVert, null, Modifier.size(20.dp), tint = tc.muted) }
        DropdownMenu(menu, { menu = false }) {
            CoversCards()
            d.sessions.forEach { s -> DropdownMenuItem(text = { Text("Open ${s.label}") }, onClick = { menu = false; onSession(s.address) }) }
            d.questionId?.let { q -> DropdownMenuItem(text = { Text("Every option") }, onClick = { menu = false; onQuestion(q) }) }
            if (DecisionModel.holdable(d)) DropdownMenuItem(text = { Text("Put on hold…") }, onClick = { menu = false; host.holding = d })
            if (d.open && !(d.legacy && d.kind == "merge")) DropdownMenuItem(text = { Text("Dismiss: it isn't mine") }, onClick = { menu = false; host.dismiss(d) })
        }
    }
}
