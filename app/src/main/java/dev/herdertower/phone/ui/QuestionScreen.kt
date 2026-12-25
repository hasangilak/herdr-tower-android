package dev.herdertower.phone.ui

import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.runtime.CompositionLocalProvider
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.herdertower.phone.api.FilePart
import dev.herdertower.phone.api.Question
import dev.herdertower.phone.api.QuestionsApi
import dev.herdertower.phone.api.TowerApiException
import dev.herdertower.phone.api.QuestionTab
import dev.herdertower.phone.api.Recommendation
import dev.herdertower.phone.data.TowerSession
import dev.herdertower.phone.voice.Take
import dev.herdertower.phone.data.Fate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/**
 * Answering a question set: one step per question (the tower's three
 * recommendations as big one-tap answers, the dialog's own options, and
 * "Other": typed, said or with files), then a review of every answer and
 * Submit. The tower types it all into the session's dialog.
 */
@Composable
fun QuestionScreen(session: TowerSession, id: String, onClose: () -> Unit, onSession: (String) -> Unit) {
    val all by session.questions.collectAsStateWithLifecycle()
    // The set it has gone on as, also after the phone was turned; and its draft, which goes along with it.
    var at by rememberSaveable(id) { mutableStateOf(id) }
    val kept by session.setsKept.collectAsStateWithLifecycle()
    val page = remember(id) { SetPage(kept.now(at), session.setDraft(at)) }
    remember(page, all, kept) { page.look(all, kept.fate(page.id), kept.now(page.id), kept.note(page.id)) }
    // Once it's over the last copy is shown.
    val q = page.shown
    val scope = rememberCoroutineScope()
    val snack = LocalSnack.current
    val context = LocalContext.current
    val perms = rememberPermissions()

    if (q == null) {
        Column(Modifier.fillMaxSize().statusBarsPadding().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(if (page.sent) "Answered" else "This question is gone.", style = MaterialTheme.typography.titleMedium, color = tc.text)
            Spacer(Modifier.height(12.dp))
            ClosePill(onClick = onClose)
        }
        return
    }
    val end = page.end()
    val done = end != SetPage.End.Open
    LaunchedEffect(end) {
        if (end == SetPage.End.Done) {
            delay(1600)
            onClose()
        }
    }
    // What is typed and picked is there again when the page is opened once more.
    LaunchedEffect(page.id, page.drafts, page.unread) {
        at = page.id
        session.keepSet(q, page.keep())
    }
    // Words that can't go in any more. (Left without a copy, they are in the queue.)
    var copied by remember(id) { mutableStateOf(false) }
    // A press that was meant for what stood there before: the notice above the question says that nothing went.
    var early by remember(page.id, end) { mutableStateOf(false) }

    val effective = QuestionModel.withDefaults(q, page.drafts)
    // The question as it is now, for what finishes later (a take, files being read).
    val latest by rememberUpdatedState(q)
    fun current(t: Int): TabDraft = QuestionModel.withDefaults(latest, page.drafts)[t] ?: TabDraft()
    // From the drafts as they are when it's set, not as they were when the work began.
    fun setDraft(t: Int, d: TabDraft) = page.set(t, d)
    /** How long each question's answer had stood still when it was picked: the smallest of them goes with the set. */
    var pressed by remember(id) { mutableStateOf(mapOf<Int, Long>()) }
    val steps = QuestionModel.steps(q)
    var stepSaved by rememberSaveable(id) { mutableStateOf(0) }
    // Kept within the set: it can change (fewer questions) while it's open.
    val step = QuestionModel.clampStep(q, stepSaved)
    // ("Submit" comes in where "Next" was: a quick tap meant for that one doesn't send answers nobody has read, see [Still].)
    fun go(to: Int) {
        stepSaved = QuestionModel.clampStep(q, to)
    }
    val reviewing = steps > 1 && step >= q.tabs.size
    val answers = if (page.unread.isEmpty()) QuestionModel.answers(q, effective) else null
    val busy = q.status == "answering" || page.busy
    // (From the press on: the page hears of its answer a moment later.)
    var going by remember(id) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val read = remember(page.id, step) { ReadThrough() }
    // Every question was looked through, and one is another now: back to that one. (A page with a field stays where it is.)
    LaunchedEffect(page.unread) { if (reviewing) page.unread.minOrNull()?.let { go(it) } }
    LaunchedEffect(page.changed) { pressed = pressed - page.changed }
    // Another page by now, with nothing to answer on it: from its beginning.
    LaunchedEffect(end) { if (end == SetPage.End.Lost) scroll.scrollTo(0) }
    // What became of the answer stands below a long question, and the button in Submit's place says only "Try again": into view, but only when it is
    // new while the page is there (not on a phone just turned), and never away from a question that is still to be read.
    val failed = QuestionModel.failed(q, page.fate, page.note)
    val says = QuestionModel.statusWords(q, page.fate, page.note)?.takeIf { !done }
    val box = remember { BringIntoViewRequester() }
    var said by remember(id) { mutableStateOf(says) }
    LaunchedEffect(says) {
        if (says != null && says != said && page.unread.isEmpty()) box.bringIntoView()
        said = says
    }
    var heard by remember(id) { mutableStateOf<Pair<Int, String>?>(null) }

    fun submit(shownMs: Long) {
        val a = answers ?: return
        if (page.busy || going) return
        if (!session.current()) return snack(DecisionModel.OLD)
        going = true
        scope.launch {
            early = false
            session.answerQuestion(q.id, a, minOf(shownMs, pressed.values.minOrNull() ?: shownMs))
                // (The tower read the dialog again: the page shows what it asks now.)
                // (Not known yet whether it is in: the page says so itself.)
                .onFailure { if (TowerSession.neverWentIn(it)) snack(if ((it as? TowerApiException)?.code == "changed") "Nothing sent: the questions have changed. Please check them." else DecisionModel.said("Couldn't answer", TowerSession.why(it))) }
            going = false
        }
    }

    // Saying an answer: a take, then the Mac transcribes and reads it as a choice, shown before it's sent.
    var take by remember { mutableStateOf<ScreenTake?>(null) }
    var interpreting by remember { mutableStateOf(false) }
    // Leaving mid-take ends it: the microphone is stopped and let go.
    DisposableEffect(Unit) { onDispose { take?.stop() } }
    fun say(t: Int) {
        take?.let { running ->
            running.stop()
            return
        }
        perms.withMic {
            val tk = ScreenTake.start(session) ?: return@withMic snack("The microphone isn't available.")
            val asked = latest.tabs.getOrNull(t)
            take = tk
            scope.launch {
                val wav = tk.finish(session)
                take = null
                if (!tk.heardSpeech) return@launch snack("Didn't hear anything.")
                interpreting = true
                session.act { it.questionVoice(latest.id, t, wav) }
                    .onSuccess { r ->
                        heard = t to r.heard
                        latest.tabs.getOrNull(t)?.let { tab -> page.heard(t, asked, QuestionModel.draftOf(r.parsed, tab, touched = true, files = current(t).files), r.heard) }
                    }
                    .onFailure { snack("Couldn't understand it: ${TowerSession.describe(it)}") }
                interpreting = false
            }
        }
    }

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        val t = step.coerceAtMost(q.tabs.lastIndex)
        if (t < 0) return@rememberLauncherForActivityResult
        scope.launch {
            val read = withContext(Dispatchers.IO) { uris.take(MAX_FILES).map { readPart(context, it) } }
            read.mapNotNull { it.exceptionOrNull() }.firstOrNull()?.let { e ->
                snack(if (e is TooBig) "${e.name} is over 50 MB: it can't go with an answer." else "Couldn't read a file.")
            }
            val d = current(t)
            setDraft(t, d.copy(files = (d.files + read.mapNotNull { it.getOrNull() }).take(MAX_FILES), touched = true))
        }
    }

    SaysAbove(q.id) { Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        Box(Modifier.fillMaxWidth().padding(top = 12.dp, start = 16.dp, end = 8.dp, bottom = 4.dp)) {
            ClosePill(modifier = Modifier.align(Alignment.Center), onClick = onClose)
            if (!done) TextButton(onClick = {
                scope.launch { session.dismissQuestion(q.id).onSuccess { onClose() }.onFailure { snack(TowerSession.describe(it)) } }
            }, Modifier.align(Alignment.CenterEnd)) { Text("Dismiss", color = tc.muted) }
        }
        LinkLine(LocalLinkSays.current)
        Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Open ${q.who}") { onSession(q.session) }, contentAlignment = Alignment.CenterStart) {
                    Text("${q.who} asks", style = MaterialTheme.typography.titleMedium, color = tc.accentHi.takeIf { tc.dark } ?: tc.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(QuestionModel.kindWord(q), style = MaterialTheme.typography.labelLarge, color = tc.faint)
            }
            if (q.context.isNotBlank()) Text("Working on: ${q.context}", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
            // Its risk and confidence once the brain recommended an answer (a tower with scoring).
            q.scores?.let { ScoresLine(it) }
            if (steps > 1 && end != SetPage.End.Lost) Progress(q, step, effective, page.unread) { go(it) }

            when {
                end == SetPage.End.Lost -> Lost(page.words(), page.fate, copied, early)
                // (The tower reads the user's words first: they can be a question to it, and then the card comes back.)
                done -> Done(if (page.sent && page.words().isNotEmpty()) "Sent" else "Answered")
                reviewing -> Review(q, effective, page.unread) { go(it) }
                q.tabs.isEmpty() -> NoTabs(q) { onSession(q.session) }
                else -> {
                    val t = step.coerceAtMost(q.tabs.lastIndex)
                    // The next question's answers stand where this one's stood: a second tap picks none of them.
                    CompositionLocalProvider(LocalAsks provides (q.id to t)) { TabPage(
                        q, t, effective[t] ?: TabDraft(), changed = t in page.changed, again = t in page.again, unread = t in page.unread, early = early, read = read,
                        onRead = {
                            // (Submit comes up by it on a set of one question, and waits by itself. "Next" doesn't.)
                            if (steps > 1) delay(STILL_MS)
                            page.read(t)
                        },
                        onDraft = { setDraft(t, it) },
                        onPick = { d, ms ->
                            pressed = pressed + (t to ms)
                            setDraft(t, d)
                        },
                        heard = heard?.takeIf { it.first == t }?.second,
                        listening = take != null, interpreting = interpreting,
                        onSay = { say(t) }, onFiles = { pickFiles.launch("*/*") },
                    ) }
                    if (steps == 1) answers?.firstOrNull()?.let { a -> Text("Your answer: " + a.choice.words(q.tabs.firstOrNull()), style = MaterialTheme.typography.bodyMedium, color = tc.muted) }
                }
            }
            says?.let { words ->
                StatusBox(words, Modifier.bringIntoViewRequester(box), failed = failed, busy = busy)
                if (failed) TextButton(onClick = { onSession(q.session) }) { Text("Open ${q.who} to answer in the terminal", color = tc.text) }
            }
            Spacer(Modifier.height(8.dp))
        }
        NotSentAbove(Modifier.padding(horizontal = 20.dp))
        val inNotice = end == SetPage.End.Lost || step in page.changed
        CompositionLocalProvider(LocalNotSent provides if (inNotice) ({ early = true }) else LocalNotSent.current) {
        if (!done) Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (step > 0) BigButton("Back", primary = false) { go(step - 1) }
            Spacer(Modifier.weight(1f))
            val last = steps == 1 || reviewing
            if (q.tabs.isNotEmpty()) {
                // (It stands where Next or Submit stood: a press meant for those shows nothing on, or the question's start would go unread.)
                if (!reviewing && step in page.unread) BigButton(showRest(read, LocalDensity.current.fontScale > 1.3f), primary = false, sends = true) { scope.launch { read.more(scroll) } }
                else if (last) BigButton(if (failed) "Try again" else "Submit", enabled = answers != null && !busy, sends = true) { submit(it) }
                else BigButton(if (step == q.tabs.lastIndex) "Review" else "Next") { go(step + 1) }
            }
        }
        else if (end == SetPage.End.Lost) Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), horizontalArrangement = Arrangement.End) {
            // It comes up by itself, where Submit stood.
            BigButton("Copy", sends = true) {
                copyWords(context, page.words().joinToString("\n\n") { it.second })
                copied = true
                session.unsentDone(page.id)
            }
        }
        }
    } }
}

/** The steps as segments: each question, then the review; tap one to go there. */
@Composable
private fun Progress(q: Question, step: Int, drafts: Map<Int, TabDraft>, unread: Set<Int>, onGo: (Int) -> Unit) {
    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (i in 0..q.tabs.size) {
                val answered = i < q.tabs.size && i !in unread && QuestionModel.choice(q.tabs[i], drafts[i] ?: TabDraft()) != null
                val name = if (i == q.tabs.size) "Review" else q.tabs[i].title.ifBlank { "Question ${i + 1}" }
                // A 48 dp tall target round the thin segment.
                Box(
                    Modifier.weight(1f).heightIn(min = 48.dp)
                        .clickable(role = Role.Tab, onClickLabel = "Go to $name") { onGo(i) }
                        .semantics {
                            contentDescription = name + if (answered) ", answered" else ""
                            selected = i == step
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(if (i == step) tc.accent else if (answered) tc.accent.copy(alpha = 0.45f) else tc.edge))
                }
            }
        }
        Text(
            if (step >= q.tabs.size) "Review your answers" else "Question ${step + 1} of ${q.tabs.size}" + q.tabs[step].title.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(),
            style = MaterialTheme.typography.labelLarge, color = tc.muted,
        )
    }
}

@Composable
private fun TabPage(
    q: Question, t: Int, d: TabDraft, changed: Boolean, again: Boolean, unread: Boolean, early: Boolean, read: ReadThrough, /** It was in view as a whole, and was another one when the user answered. */ onRead: suspend () -> Unit, onDraft: (TabDraft) -> Unit, /** One that was tapped, and how long it had stood still. */ onPick: (TabDraft, Long) -> Unit,
    heard: String?, listening: Boolean, interpreting: Boolean, onSay: () -> Unit, onFiles: () -> Unit,
) {
    val tab = q.tabs[t]
    val notice = remember { BringIntoViewRequester() }
    val done by rememberUpdatedState(onRead)
    LaunchedEffect(q.id, t, unread) {
        if (!unread) return@LaunchedEffect
        notice.fromItsTop()
        snapshotFlow { read.doneAt }.first { it != null }
        done()
    }
    Column(Modifier.bringIntoViewRequester(notice), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (changed) InDialog(TypedFor.changed(again, early))
        Text(tab.question.ifBlank { q.title }, Modifier.readThrough(read), style = MaterialTheme.typography.headlineSmall, color = tc.text)
    }
    if (q.detail.isNotBlank()) {
        Text(
            q.detail, Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(tc.codeOnGround).padding(12.dp).heightIn(max = 220.dp).nestedScroll(TextScroll).verticalScroll(rememberScrollState()),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = tc.codeText,
        )
    }
    if (tab.multi) Text("Pick any number.", style = MaterialTheme.typography.bodySmall, color = tc.faint)

    // The tower's three answers: never waited for.
    val recs = q.recommendationsFor(t)
    if (q.recommendations == null) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics { contentDescription = "The tower is thinking of answers" }) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = tc.muted)
            Spacer(Modifier.width(10.dp))
            Text("Thinking of three answers… you can answer already.", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
        }
    } else recs.forEachIndexed { i, r ->
        RecommendationCard(r, recommended = i == 0, selected = QuestionModel.matches(tab, d, r)) {
            onPick(QuestionModel.draftOf(r.parsed, tab, touched = true, files = d.files), it)
        }
    }

    if (tab.options.isNotEmpty()) {
        Text(if (recs.isEmpty()) "Options" else "All options", style = MaterialTheme.typography.labelLarge, color = tc.faint, modifier = Modifier.padding(top = 6.dp))
        Column(Modifier.clip(RoundedCornerShape(18.dp)).border(1.dp, tc.edge, RoundedCornerShape(18.dp))) {
            tab.options.forEachIndexed { i, o ->
                val on = i in d.picks
                val still = rememberStill(o.label)
                Row(
                    Modifier.still(still).fillMaxWidth().clickable(role = if (tab.multi) Role.Checkbox else Role.RadioButton, onClick = still.tap { onPick(QuestionModel.toggle(tab, d, i), it) })
                        .background(if (on) tc.accent.copy(alpha = 0.12f) else Color.Transparent).padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val icon: ImageVector = if (tab.multi) (if (on) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank) else (if (on) Icons.Filled.RadioButtonChecked else Icons.Filled.RadioButtonUnchecked)
                    Icon(icon, null, Modifier.size(22.dp), tint = if (on) tc.accent else tc.muted)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(o.label, style = MaterialTheme.typography.bodyLarge, color = tc.text)
                        if (o.description.isNotBlank()) Text(o.description, style = MaterialTheme.typography.bodySmall, color = tc.muted)
                    }
                }
            }
        }
    }

    if (tab.allowsOther) {
        Text("Other / my own answer", style = MaterialTheme.typography.labelLarge, color = tc.faint, modifier = Modifier.padding(top = 6.dp))
        OutlinedTextField(
            d.other, { onDraft(QuestionModel.type(tab, d, it)) },
            Modifier.fillMaxWidth(), minLines = 2, maxLines = 8,
            placeholder = { Text(if (tab.multi) "Add something of your own" else "Type it, or say it", color = tc.faint) },
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = tc.text, unfocusedTextColor = tc.text, focusedBorderColor = tc.accent, unfocusedBorderColor = tc.edge, cursorColor = tc.accent),
            shape = RoundedCornerShape(18.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallAction(if (listening) Icons.Filled.Stop else Icons.Filled.Mic, if (listening) "Listening… tap to stop" else "Say it", active = listening, onClick = onSay)
            Spacer(Modifier.width(10.dp))
            SmallAction(Icons.Filled.AttachFile, "Files", onClick = onFiles)
            if (interpreting) {
                Spacer(Modifier.width(10.dp))
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = tc.muted)
            }
        }
        heard?.let { Text("Heard: “$it”", style = MaterialTheme.typography.bodySmall, color = tc.muted) }
        d.files.forEachIndexed { i, f ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.AttachFile, null, Modifier.size(16.dp), tint = tc.muted)
                Spacer(Modifier.width(6.dp))
                Text(f.name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = tc.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Box(
                    Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Remove ${f.name}") { onDraft(d.copy(files = d.files.filterIndexed { j, _ -> j != i }, touched = true)) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Close, "Remove ${f.name}", Modifier.size(20.dp), tint = tc.muted)
                }
            }
        }
        if (d.files.isNotEmpty() && d.other.isBlank()) Text("Files go with your own words: type a line about them.", style = MaterialTheme.typography.bodySmall, color = tc.faint)
    }
}

/** One of the tower's answers: big, one tap. The first is its pick. */
@Composable
private fun RecommendationCard(r: Recommendation, recommended: Boolean, selected: Boolean, onClick: (Long) -> Unit) {
    val still = rememberStill(r.label)
    val shape = RoundedCornerShape(20.dp)
    Column(
        Modifier.still(still).fillMaxWidth().clip(shape)
            .background(if (selected) tc.accent.copy(alpha = if (tc.dark) 0.26f else 0.16f) else tc.card)
            .border(if (selected) 2.dp else 1.dp, if (selected) tc.accent else tc.edge, shape)
            .clickable(role = Role.RadioButton, onClickLabel = "Answer ${r.label}", onClick = still.tap(onClick))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(r.label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = tc.text, fontWeight = FontWeight.SemiBold)
            if (recommended) Text(
                "Recommended", Modifier.clip(CircleShape).background(tc.accent).padding(horizontal = 10.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelMedium, color = tc.onAccent,
            )
            if (selected) {
                Spacer(Modifier.width(8.dp))
                Icon(Icons.Filled.Check, "Chosen", Modifier.size(20.dp), tint = tc.accent)
            }
        }
        if (r.why.isNotBlank()) Text(r.why, style = MaterialTheme.typography.bodyMedium, color = tc.muted)
    }
}

/** Every question with its answer; tap one to change it. */
@Composable
private fun Review(q: Question, drafts: Map<Int, TabDraft>, unread: Set<Int>, onEdit: (Int) -> Unit) {
    q.tabs.forEachIndexed { t, tab ->
        val c = QuestionModel.choice(tab, drafts[t] ?: TabDraft())
        GlassCard(onClick = { onEdit(t) }) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(tab.title.ifBlank { "Question ${t + 1}" }, style = MaterialTheme.typography.labelLarge, color = tc.faint)
                Text(tab.question, style = MaterialTheme.typography.bodyMedium, color = tc.muted)
                if (t in unread) Text("The question has changed: tap to check your answer", style = MaterialTheme.typography.bodyMedium, color = tc.failed)
                Text(c?.words(tab) ?: "Not answered yet: tap to answer", style = MaterialTheme.typography.titleMedium, color = if (c == null) tc.failed else tc.text)
                val files = drafts[t]?.files.orEmpty()
                if (c != null && files.isNotEmpty() && (drafts[t]?.other?.isNotBlank() == true)) Text("with ${plural(files.size, "file")}", style = MaterialTheme.typography.bodySmall, color = tc.muted)
            }
        }
    }
}

/** A set with no questions the phone can show: its words, and the way to the terminal. */
@Composable
private fun NoTabs(q: Question, onSession: () -> Unit) {
    Text(q.title.ifBlank { "${q.who} is waiting for an answer." }, style = MaterialTheme.typography.headlineSmall, color = tc.text)
    if (q.detail.isNotBlank()) Text(q.detail, style = MaterialTheme.typography.bodyMedium, color = tc.muted)
    Text("There's nothing to pick here: answer it in the session.", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
    TextButton(onClick = onSession) { Text("Open ${q.who} to answer in the terminal", color = tc.text) }
}

@Composable
private fun StatusBox(words: String, modifier: Modifier, failed: Boolean, busy: Boolean) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier.fillMaxWidth().clip(shape).background(if (failed) tc.code else tc.card).then(if (failed) Modifier.border(1.dp, tc.failed, shape) else Modifier).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = tc.accent)
            Spacer(Modifier.width(12.dp))
        }
        // (As on a card: the red is in the icon and the edge, the words keep their contrast.)
        if (failed) {
            Icon(Icons.Filled.ErrorOutline, null, Modifier.size(18.dp), tint = tc.failed)
            Spacer(Modifier.width(10.dp))
        }
        Text(words, style = MaterialTheme.typography.bodyMedium, color = if (failed) tc.codeText else tc.text)
    }
}

@Composable
private fun Done(what: String) {
    Column(Modifier.fillMaxWidth().padding(top = 40.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(64.dp).clip(CircleShape).background(tc.done.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Check, null, Modifier.size(36.dp), tint = tc.done)
        }
        Text(what, style = MaterialTheme.typography.headlineSmall, color = tc.text)
    }
}

/** The set is over, and what the user typed for it didn't go in: their words, to take along. */
@Composable
private fun Lost(words: List<Pair<String, String>>, fate: Fate, copied: Boolean, early: Boolean) {
    InDialog(TypedFor.over(fate, early, copied))
    words.forEach { (question, own) ->
        GlassCard {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(question, style = MaterialTheme.typography.bodyMedium, color = tc.muted)
                Text(own, style = MaterialTheme.typography.titleMedium, color = tc.text)
            }
        }
    }
}

@Composable
private fun BigButton(text: String, primary: Boolean = true, enabled: Boolean = true, /** It sends the answers: a press counts only when it stood still. */ sends: Boolean = false, onClick: (Long) -> Unit) {
    val still = rememberStill(text, enabled)
    Box(
        (if (sends) Modifier.still(still) else Modifier).heightIn(min = 52.dp).clip(CircleShape)
            .then(if (primary && enabled) Modifier.background(tc.accentBrush) else Modifier.border(1.dp, tc.edge, CircleShape))
            .clickable(enabled = enabled, role = Role.Button, onClick = if (sends) still.tap(onClick) else ({ onClick(0) }))
            .padding(horizontal = 28.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.titleMedium, color = if (primary && enabled) tc.onAccent else if (enabled) tc.text else tc.faint, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun SmallAction(icon: ImageVector, label: String, active: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.clip(CircleShape).background(if (active) tc.accent else tc.card).border(1.dp, tc.edge, CircleShape)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = if (active) tc.onAccent else tc.text)
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (active) tc.onAccent else tc.text)
    }
}

/** How many files go with one answer. */
private const val MAX_FILES = 6

/** The most a file for an answer may be. */
internal const val MAX_FILE_BYTES = 50L * 1024 * 1024

/** A picked file over [MAX_FILE_BYTES]. */
internal class TooBig(val name: String) : Exception("$name is too big")

/**
 * A picked file as a part to send (up to 50 MB): copied to a file in the
 * cache, so it isn't held in memory, and refused as [TooBig] before
 * reading when the provider says its size.
 */
private fun readPart(context: android.content.Context, uri: Uri): Result<FilePart> = runCatching {
    val cr = context.contentResolver
    var name = "file"
    var size = -1L
    cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            if (!c.isNull(0)) name = c.getString(0)
            if (!c.isNull(1)) size = c.getLong(1)
        }
    }
    if (size > MAX_FILE_BYTES) throw TooBig(name) // the size the picker says: refused before reading a byte
    val mime = cr.getType(uri) ?: "application/octet-stream"
    val dir = java.io.File(context.cacheDir, "answer-files").apply { mkdirs() }
    // Those from earlier answers (a day old) go.
    dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 24 * 3600_000L }?.forEach { it.delete() }
    val out = java.io.File(dir, "${java.util.UUID.randomUUID()}-${name.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(80)}")
    val input = cr.openInputStream(uri) ?: throw java.io.IOException("can't open $name")
    copyCapped(name, input, out)
    FilePart(name, mime, file = out)
}

/**
 * Streams [from] into [out] (never the whole file in memory), refusing it as
 * [TooBig] once it passes [max] (a picker may not know the size); on any
 * failure the partial copy is deleted.
 */
internal fun copyCapped(name: String, from: java.io.InputStream, out: java.io.File, max: Long = MAX_FILE_BYTES) {
    try {
        from.use { input ->
            out.outputStream().use { to ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > max) throw TooBig(name)
                    to.write(buf, 0, n)
                }
            }
        }
    } catch (e: Exception) {
        out.delete()
        throw e
    }
}

/**
 * A take from the microphone for a screen (a question's answer, words for
 * the tower): it ends by itself after a pause, or with [stop]. [finish]
 * runs in the session's scope, so the microphone is stopped and let go even
 * when the screen goes away mid-take; the screen calls [stop] then.
 */
internal class ScreenTake private constructor(private val take: Take) {
    private val asked = CompletableDeferred<Unit>()

    val heardSpeech: Boolean get() = take.heardSpeech

    /** Ends the take now (a tap on Stop, or leaving the screen). */
    fun stop() {
        asked.complete(Unit)
    }

    /** Waits for the take to end (by itself or [stop]), then stops the microphone: the take as a WAV. */
    suspend fun finish(session: TowerSession): ByteArray = session.scope.async {
        select {
            take.ended.onAwait {}
            asked.onAwait {}
        }
        take.stop()
    }.await()

    companion object {
        /** Starts one, or null when the microphone can't be had. */
        fun start(session: TowerSession): ScreenTake? =
            runCatching { Take.start(session.scope, endOnSilence = true) }.getOrNull()?.let { ScreenTake(it) }
    }
}
