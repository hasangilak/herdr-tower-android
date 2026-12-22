package dev.herdertower.phone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionPr
import dev.herdertower.phone.api.MergesApi
import dev.herdertower.phone.api.Pr

/** Less room than this for the card: a small phone, or the keyboard. */
private val SHORT = 460.dp

/** One answer of the open card. The [pick] is first and the only filled one; [why] stands under its words. */
private class Answer(val label: String, val pick: Boolean = false, val why: String = "", val enabled: Boolean = true, val busy: Boolean = false, /** Its line is never cut. */ val whole: Boolean = false, val act: () -> Unit)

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
    showSpace: Boolean = true,
    /** While the user types to the tower on a small screen there is no room for both: its words stay, its answers wait. */
    answers: Boolean = true,
) {
    val known by host.prs.collectAsStateWithLifecycle()
    val sets by host.questions.collectAsStateWithLifecycle()
    val towerState by host.state.collectAsStateWithLifecycle()
    val chain = if (d.kind == "merge") remember(towerState?.merges, d.id) { MergesApi.of(MergesApi.parse(towerState?.merges), d.id) } else null
    val blocked = DecisionModel.blockedSet(d, sets)
    val face = remember(d) { FaceModel.face(d) }
    // The tower can put other answers in the place of these while the card is open: the tap meant for one before does nothing.
    val offered = d.options.map { it.label } to blocked?.id
    // Nor in the moment an old card's answers can be tapped again, with what it asks now.
    val current = LocalCurrent.current
    LaunchedEffect(offered, room, current, answers, d.title, d.again?.atMs) { host.tookPlace(d.id) }
    val warning = FaceModel.warning(d, LocalImpact.current)
    var warned by remember(d.id, warning == null) { mutableIntStateOf(0) }
    var open by rememberSaveable(d.id) { mutableStateOf(false) }
    var headCut by remember(d.id) { mutableStateOf(false) }
    var aboutCut by remember(d.id) { mutableStateOf(false) }
    val words = rememberScrollState()
    // Details open under what is read already: they come into view, the headline stays reachable above.
    var detailsAt by remember(d.id) { mutableIntStateOf(0) }
    LaunchedEffect(open) { if (open && detailsAt > 0) words.animateScrollTo(detailsAt) else if (!open) words.animateScrollTo(0) }
    val big = LocalDensity.current.fontScale > 1.3f
    // A short screen: a smaller headline and a reason of one line, so a line or two of what it is about still show above the answers.
    val short = room < SHORT
    val shape = RoundedCornerShape(22.dp)
    // How far down the question reaches: that much always stays above the answers.
    var asked by remember(d.id) { mutableIntStateOf(0) }
    BoxWithConstraints(modifier) {
        // On its side the phone has width and no height: the words left, the answers right, both always in view.
        val sideways = maxWidth > 480.dp && room < 360.dp
        val most = with(LocalDensity.current) { FaceModel.answersMost(maxHeight.value - warned.toDp().value, room.value, asked.toDp().value, big) }.dp
        val frame = Modifier.fillMaxWidth().clip(shape).background(tc.card.copy(alpha = (tc.card.alpha * 1.7f).coerceAtMost(1f)))
            .border(1.5.dp, tc.decisionInk.copy(alpha = 0.55f), shape)
        val says: @Composable (Modifier) -> Unit = { place ->
            Column(
                place.padding(top = 6.dp).verticalScroll(words).padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        listOfNotNull(FaceModel.line(d, now, showSpace).ifEmpty { null }, if (d.back != null) "back from hold" else if (d.again != null) "asked again" else null).joinToString(" · "),
                        Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = tc.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    CardMenu(d, host, onQuestion, onSession)
                }
                Text(
                    face.head, Modifier.onPlaced { asked = it.positionInParent().y.toInt() + it.size.height }.semantics { heading() }, style = MaterialTheme.typography.titleLarge.let { if (short) it.copy(fontSize = 19.sp, lineHeight = 23.sp) else it.copy(lineHeight = 27.sp) }, color = tc.text,
                    fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis, onTextLayout = { headCut = it.hasVisualOverflow },
                )
                // Whole: what is left out here is what the user didn't know when they answered. Only a very long command is cut, and says so.
                if (d.kind == "merge") MergeFace(d, host, known) { aboutCut = it }
                else if (face.summary.isNotEmpty()) Text(
                    face.summary,
                    if (face.code) Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tc.screen).padding(10.dp) else Modifier,
                    style = if (face.code) MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.bodyMedium,
                    color = if (face.code) tc.screenText else tc.text, maxLines = if (face.code) COMMAND_LINES else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis, onTextLayout = { aboutCut = it.hasVisualOverflow },
                )
                if (!open && (aboutCut || FaceModel.more(d, face) != null)) Text(if (face.code) "It goes on: Details has all of it." else "There is more in Details.", style = MaterialTheme.typography.bodySmall, color = tc.muted)
                d.error?.let { Notice("It didn't go in: $it", Icons.Filled.ErrorOutline) }
                if (open) Column(Modifier.onPlaced { detailsAt = it.positionInParent().y.toInt() }.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    HorizontalDivider(color = tc.edge)
                    CardDetails(d, face, headCut, aboutCut)
                }
            }
        }
        val taps: @Composable (Modifier) -> Unit = { place ->
            Column(
                // They stand on the card's lower edge: when there is more or less room for them (a line came or went above) they are somewhere else.
                place.onSizeChanged { host.tookPlace(d.id) }.verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = if (short) 0.dp else 4.dp),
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
                        answersOf(d, host, known, blocked, onQuestion).forEach { a -> AnswerButton(a, short, Modifier.alpha(if (d.sending && !a.busy) 0.35f else 1f)) }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val more = moreWords(d, host, onQuestion)
                    if (more != null && d.open) TextButton(onClick = more.second, modifier = Modifier.heightIn(min = 48.dp)) { Text(more.first, color = tc.text, fontWeight = FontWeight.Medium) }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (open) "Less ▴" else "Details ▾", color = tc.muted) }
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
                if (words.canScrollForward) Text(
                    // Short where there is little room: it must not lie on the question itself.
                    if (short || big) "More ↓" else "More to read ↓", Modifier.semantics { contentDescription = "More to read" }.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 4.dp).clip(RoundedCornerShape(10.dp)).background(tc.screen).padding(horizontal = 10.dp, vertical = 4.dp),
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
                HorizontalDivider(color = if (words.canScrollForward || words.canScrollBackward) tc.edge else Color.Transparent)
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
private fun answersOf(d: Decision, host: DecisionHost, known: Map<String, Pr>, blocked: dev.herdertower.phone.api.Question?, onQuestion: (String) -> Unit): List<Answer> = buildList {
    if (d.kind == "merge") {
        val all = if (perPr(d) && !d.legacy) DecisionModel.mergeAllLabel(d, known) else null
        val goes = DecisionModel.goes(d, known)
        when {
            all != null -> add(Answer(all + FaceModel.oneBase(goes), pick = true, why = FaceModel.mergeWhy(goes), whole = true) { host.mergeAllTapped(d, goes) })
            goes.size == 1 -> goes.first().let { p ->
                add(Answer("Merge" + (if (d.prs.size > 1) " #${p.number}" else "") + FaceModel.oneBase(goes), pick = true, why = FaceModel.checks(p)) { host.answer(d, d.prs.indexOf(p)) })
            }
            // None goes in: what each waits for is on its line above. What its session can do about it is the answer then.
            d.prs.size == 1 -> {
                val pr = known[d.prs.first().key]
                val offer = pr?.let { PrModel.resolveOffer(it, host.resolveOn.value, host.resolves[it.id]) }
                add(Answer(DecisionModel.leftOutLabel(d, 0, known), enabled = false) {})
                if (pr != null && offer != null) add(Answer(offer, pick = true, why = "Its session does it. It is yours to merge after.", busy = host.resolves[pr.id] is ResolveStep.Asking) { host.resolve(d, pr) })
            }
        }
        return@buildList
    }
    if (DecisionModel.answerable(d)) DecisionModel.answerOrder(d).forEach { i ->
        val o = d.options[i]
        add(Answer(o.label, o.pick, if (o.pick) o.why else "", busy = d.sending && host.sent == d.id to i) { host.answer(d, i) })
    }
    if (blocked != null) {
        val opts = DecisionModel.blockedOptions(blocked)
        if (opts.isNotEmpty() && blocked.tabs.size == 1) opts.forEach { o -> add(Answer(o.label, o.pick, if (o.pick) o.why else "") { host.answerSet(d, blocked, o.label) }) }
        else add(Answer(if (blocked.tabs.size > 1) "Answer the ${blocked.tabs.size} questions" else "Answer", pick = true) { onQuestion(blocked.id) })
        d.sessions.firstOrNull { it.address == blocked.session }?.let { s -> add(Answer(DecisionModel.showLabel(d, s)) { host.show(s) }) }
    } else when (DecisionModel.fallback(d)) {
        DecisionModel.Fallback.Questions -> add(Answer("Answer the questions", pick = true) { d.questionId?.let(onQuestion) })
        DecisionModel.Fallback.Words -> add(Answer("Answer in my words", pick = true) { host.words = d })
        DecisionModel.Fallback.Show -> d.sessions.filter { it.address.isNotBlank() }.forEachIndexed { i, s -> add(Answer(DecisionModel.showLabel(d, s), pick = i == 0, why = if (i == 0) "It is answered in the session itself." else "") { host.show(s) }) }
        DecisionModel.Fallback.None -> {}
    }
}

@Composable
private fun AnswerButton(a: Answer, short: Boolean, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(16.dp)
    // An old card (no connection, or the queue not read yet): its answers show and can't be tapped.
    val on = a.enabled && LocalCurrent.current
    val fg = if (!on) tc.muted else if (a.pick) tc.onDecision else tc.text
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape)
            .then(if (a.pick && on) Modifier.background(tc.decision) else Modifier.background(tc.text.copy(alpha = 0.06f)).border(1.dp, tc.text.copy(alpha = 0.22f), shape))
            .clickable(enabled = on, role = Role.Button, onClickLabel = a.label, onClick = a.act)
            .semantics { if (!on) disabled() }.padding(horizontal = 14.dp, vertical = if (short) 7.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            // A long answer is whole in smaller letters: what is tapped is always read in full.
            Text(a.label, style = if (a.label.length > 60) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge, color = fg, fontWeight = FontWeight.SemiBold)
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
        Modifier.fillMaxWidth().clip(shape).background(tc.screen).border(1.dp, tc.failed, shape).padding(horizontal = 10.dp, vertical = 8.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = tc.failed)
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = tc.screenText, maxLines = lines, overflow = TextOverflow.Ellipsis)
    }
}

/** A merge card's middle: what its PR does and what to mind; with several, a line for each. */
@Composable
private fun MergeFace(d: Decision, host: DecisionHost, known: Map<String, Pr>, onCut: (Boolean) -> Unit) {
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
                    TextButton(onClick = { host.resolve(d, pr) }, enabled = !asking && LocalCurrent.current, modifier = Modifier.heightIn(min = 48.dp).offset(x = (-12).dp)) {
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
    // Also under a break, unless the break is all that the review is needed for.
    if (scoreShown(p.score, p.impact)) PrModel.scoreShort(p.score)?.takeIf { it.second }?.let { (line, _) -> Text(line, style = MaterialTheme.typography.bodySmall, color = tc.decisionInk, maxLines = 2, overflow = TextOverflow.Ellipsis) }
}

/** Everything the face leaves out, in sentences: what was cut there, who asks, why it is the user's, the risk, then the message or command whole. */
@Composable
private fun CardDetails(d: Decision, face: FaceModel.Face, headCut: Boolean, aboutCut: Boolean) {
    DecisionModel.topLine(d)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = tc.decisionInk) }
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
    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.requiredSize(48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "More for this decision") { menu = true }.semantics { contentDescription = "More for this decision" },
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
