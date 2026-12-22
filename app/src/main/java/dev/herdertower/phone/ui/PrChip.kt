package dev.herdertower.phone.ui

import androidx.compose.ui.input.nestedscroll.nestedScroll
import android.content.Intent
import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Merge
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import dev.herdertower.phone.api.MergeConfirm
import dev.herdertower.phone.api.Pr
import dev.herdertower.phone.data.TowerSession

@Composable
private fun toneColor(t: PrModel.Tone): Color = when (t) {
    PrModel.Tone.Good -> tc.done
    PrModel.Tone.Bad -> tc.failed
    PrModel.Tone.Pending -> tc.pending
    PrModel.Tone.Quiet -> tc.faint
}

private fun toneIcon(t: PrModel.Tone): ImageVector = when (t) {
    PrModel.Tone.Good -> Icons.Filled.CheckCircle
    PrModel.Tone.Bad -> Icons.Filled.Error
    PrModel.Tone.Pending -> Icons.Filled.HourglassTop
    PrModel.Tone.Quiet -> Icons.Filled.Block
}

/** Opens the PR on GitHub (the browser, or GitHub's app). */
fun openPr(context: android.content.Context, pr: Pr): Boolean {
    val url = pr.url.ifBlank { pr.ref?.let { "https://github.com/${it.owner}/${it.repo}/pull/${it.number}" } } ?: return false
    return runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
}

/** A small status line with its icon: "Checks passing", "Conflicts with main". */
@Composable
private fun StatusBit(text: String, tone: PrModel.Tone) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(toneIcon(tone), null, Modifier.size(15.dp), tint = toneColor(tone))
        Text(" $text", style = MaterialTheme.typography.labelMedium, color = if (tone == PrModel.Tone.Bad) tc.failed else tc.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * A PR a session opened, in the chat: its number, repo, title and branches,
 * the checks and conflicts, "Waiting for you" when its session waits on the
 * merge, and Merge. Tap it to open the PR; it changes in place as the tower
 * hears from GitHub.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PrChip(pr: Pr, onMerge: () -> Unit, modifier: Modifier = Modifier, highlighted: Boolean = false, at: Long = 0) {
    val context = LocalContext.current
    val snack = LocalSnack.current
    val phase = PrModel.phase(pr)
    val waiting = phase == PrModel.Phase.Waiting
    val done = phase == PrModel.Phase.Merged || phase == PrModel.Phase.Closed
    val shape = RoundedCornerShape(22.dp)
    val edge = when {
        highlighted -> tc.accentHi
        waiting -> tc.blocked.copy(alpha = 0.7f)
        else -> tc.edge
    }
    val reduce = LocalReduceMotion.current
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (highlighted) tc.accent.copy(alpha = if (tc.dark) 0.22f else 0.14f) else tc.card)
            .border(if (waiting || highlighted) 1.5.dp else 1.dp, edge, shape)
            .clickable(role = Role.Button, onClickLabel = "Open the PR on GitHub") { if (!openPr(context, pr)) snack("No link for this PR yet.") }
            .then(if (reduce) Modifier else Modifier.animateContentSize())
            .padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // The heading row speaks for the chip; the buttons below speak for themselves.
        Column(Modifier.semantics(mergeDescendants = true) { contentDescription = PrModel.describe(pr) }, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Merge, null, Modifier.size(18.dp), tint = if (phase == PrModel.Phase.Merged) tc.done else if (done) tc.faint else tc.accentHi)
                Spacer(Modifier.width(8.dp))
                Text(PrModel.heading(pr), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = tc.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                when (phase) {
                    PrModel.Phase.Waiting -> Pill("Waiting for you", tc.blocked)
                    PrModel.Phase.Draft -> Pill("Draft", tc.faint)
                    PrModel.Phase.InReview -> Pill("In review", tc.faint)
                    PrModel.Phase.Fixing -> Pill("Being fixed", tc.fixing)
                    PrModel.Phase.Merged -> Pill(PrModel.mergedPill(pr), tc.done)
                    PrModel.Phase.Closed -> Pill("Closed", tc.faint)
                    else -> if (at > 0) Text(clock(at), style = MaterialTheme.typography.labelSmall, color = tc.faint)
                }
                Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.padding(start = 6.dp).size(14.dp), tint = tc.faint)
            }
            Text(
                pr.title.ifBlank { "Looking it up on GitHub…" },
                style = MaterialTheme.typography.titleSmall, color = if (done) tc.muted else tc.text, fontWeight = FontWeight.SemiBold,
                maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            val sub = listOf(PrModel.branches(pr), pr.name).filter { it.isNotBlank() }.joinToString(" · ")
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = tc.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val closed = PrModel.closedLine(pr)
            if (closed != null) {
                StatusBit(closed, if (phase == PrModel.Phase.Merged) PrModel.Tone.Good else PrModel.Tone.Quiet)
            } else if (pr.state.isNotBlank()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val (c, ct) = PrModel.checks(pr)
                    StatusBit(c, ct)
                    PrModel.mergeable(pr)?.let { (m, mt) -> StatusBit(m, mt) }
                }
            }
            // Whether a person should read it before it merges: amber when it needs review, cyan when low risk.
            // A breaking change first, in rose: what breaks and who uses it.
            BreakingBox(pr.impact)
            if (scoreShown(pr.score, pr.impact)) PrModel.score(pr.score)?.let { (line, needs) -> ScoreLine(line, needs) }
            // Its plan's checks: all passed (cyan), or which are missing (amber; rose when one failed).
            ValidationLine(pr.validation)
            // Nothing outside depends on what it changes: said quietly.
            QuietImpactLine(pr.impact)
            // Its session resolves its conflicts (or brings it up to date): the tower's to finish, not the user's to merge yet.
            PrModel.fixLine(pr)?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = if (phase == PrModel.Phase.Fixing) tc.accentHi else tc.decisionInk, fontWeight = FontWeight.Medium, maxLines = 3, overflow = TextOverflow.Ellipsis) }
            pr.review?.takeIf { phase == PrModel.Phase.InReview && it.line.isNotBlank() }?.let { Text(it.line, style = MaterialTheme.typography.labelMedium, color = tc.muted, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            PrModel.autoFailed(pr)?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = tc.faint, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            pr.error?.takeIf { pr.open }?.let {
                Text("The Mac couldn't ask GitHub lately: $it", style = MaterialTheme.typography.labelSmall, color = tc.faint, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        // Its checks, how each stands and the evidence given, and its edge cases: folded until asked for.
        pr.validation?.takeIf { LocalValidation.current && (it.checks.isNotEmpty() || it.edgeCases.isNotEmpty()) }?.let { v ->
            var shown by rememberSaveable(pr.id) { mutableStateOf(false) }
            Row(
                Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button, onClickLabel = if (shown) "Hide its checks" else "Show its checks") { shown = !shown }
                    .padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(if (shown) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, null, Modifier.size(18.dp), tint = tc.accentHi)
                Text(
                    if (shown) " Hide the checks" else " Show the checks and edge cases", style = MaterialTheme.typography.labelLarge,
                    color = tc.accentHi, fontWeight = FontWeight.Medium,
                )
            }
            if (shown) ChecksBlock(v.checks, v.edgeCases, real = true, modifier = Modifier.padding(bottom = 4.dp))
        }
        val button = PrModel.mergeButton(pr)
        if (button != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(button.why.orEmpty(), Modifier.weight(1f).padding(end = 8.dp), style = MaterialTheme.typography.labelSmall, color = tc.faint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                MergeButton("Merge", enabled = button.enabled, prominent = waiting, label = "Merge PR #${pr.number}", why = button.why, sends = false) { onMerge() }
            }
        }
    }
}

/** A PR's review score in a line: amber when it needs review, cyan when low risk (the chip and the merge card's rows). */
@Composable
fun ScoreLine(line: String, needsReview: Boolean, modifier: Modifier = Modifier) {
    Text(
        line, modifier, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium,
        color = if (needsReview) tc.decisionInk else tc.ok,
    )
}

@Composable
private fun Pill(text: String, color: Color) {
    Text(
        text, Modifier.padding(start = 8.dp).clip(CircleShape).background(color.copy(alpha = 0.16f)).border(1.dp, color.copy(alpha = 0.5f), CircleShape).padding(horizontal = 10.dp, vertical = 3.dp),
        style = MaterialTheme.typography.labelMedium, color = color, fontWeight = FontWeight.SemiBold, maxLines = 1,
    )
}

/** A 48dp pill button; [danger] for the merge that goes past failing checks. */
@Composable
private fun MergeButton(text: String, enabled: Boolean, prominent: Boolean, modifier: Modifier = Modifier, label: String = text, why: String? = null, danger: Boolean = false, icon: ImageVector = Icons.Filled.Merge, /** False: it only opens the sheet, which looks first. */ sends: Boolean = true, onClick: (Long) -> Unit) {
    val still = rememberStill(text, enabled)
    val bg = when {
        !enabled -> tc.faint.copy(alpha = 0.18f)
        danger -> tc.failed
        prominent -> tc.text
        else -> tc.accent
    }
    val fg = when {
        !enabled -> tc.faint
        danger -> tc.onFailed
        prominent -> tc.bgTop
        else -> if (tc.calm) tc.onAccent else Color.White
    }
    Box(
        (if (sends) modifier.still(still) else modifier).heightIn(min = 48.dp).widthIn(min = 96.dp).clip(CircleShape).background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = if (sends) still.tap(onClick) else ({ onClick(0) }))
            .semantics {
                contentDescription = label
                if (!enabled) {
                    disabled()
                    why?.let { stateDescription = "Not possible: $it" }
                }
            }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(18.dp), tint = fg)
            Spacer(Modifier.width(6.dp))
            Text(text, style = MaterialTheme.typography.labelLarge, color = fg, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun QuietButton(text: String, modifier: Modifier = Modifier, icon: ImageVector? = null, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 48.dp).widthIn(min = 88.dp).clip(CircleShape).border(1.dp, tc.edge, CircleShape)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            icon?.let { Icon(it, null, Modifier.size(18.dp), tint = tc.text); Spacer(Modifier.width(6.dp)) }
            Text(text, style = MaterialTheme.typography.labelLarge, color = tc.text, maxLines = 1)
        }
    }
}

/**
 * Merging [pr]: asks the tower what it would do (repo, number, base, checks,
 * method, warnings), then merges with that answer's token; failing checks
 * need a second, explicit yes. A failure shows a card with Look again.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MergeSheet(
    session: TowerSession, pr: Pr, onDismiss: () -> Unit,
    /** Where it is in a merge of several ("1 of 2 in this merge: #839, then #842"), shown over its title. */
    chain: String? = null,
    /** Merged: the next of a merge of several opens instead of the sheet closing. */
    onMerged: (() -> Unit)? = null,
    /** What it does, in a sentence or two, as its merge card says it. */
    about: String? = null,
) {
    val ref = pr.ref
    if (ref == null) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    CoversCards()
    val snack = LocalSnack.current
    var step by remember(pr.id) { mutableStateOf<MergeStep>(MergeStep.Looking()) }
    // "Resolve conflicts": its session asked (or being asked); the tower's line, or why it couldn't be.
    var resolve by remember(pr.id) { mutableStateOf<ResolveStep?>(null) }
    val resolveOn by session.resolveSupported.collectAsStateWithLifecycle()
    LaunchedEffect(resolve) {
        if (resolve != ResolveStep.Asking) return@LaunchedEffect
        session.resolveConflicts(ref)
            .onSuccess { r ->
                val line = PrModel.resolvedLine(r, pr)
                resolve = ResolveStep.Asked(line)
                snack(line)
            }
            .onFailure { resolve = ResolveStep.Failed(PrModel.resolveFailed(it)) }
    }
    // While it merges the sheet stays: the answer must be seen.
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { it != SheetValue.Hidden || step !is MergeStep.Merging })
    // The PR as the step was taken on it (as the phone had it once the look came back): when it changes, the step is over.
    var seen by remember(pr.id) { mutableStateOf<Pr?>(null) }
    fun land(next: MergeStep) {
        seen = session.prs.value[pr.id] ?: pr
        step = next
    }
    // Each look and each try is its own call; whatever step it leads to, the sheet shows.
    LaunchedEffect(step) {
        when (val s = step) {
            is MergeStep.Looking -> session.confirmMerge(ref)
                .onSuccess { land(MergeStep.looked(it, System.currentTimeMillis(), s.note)) }
                .onFailure { land(MergeStep.lookFailed(it, s.last)) }
            is MergeStep.Merging -> session.merge(ref, s.confirm.token, s.override, s.shownMs)
                .onSuccess {
                    step = MergeStep.merged(it)
                    snack("Merged PR #${ref.number} into ${s.confirm.pr.base.ifBlank { pr.base }}")
                    (onMerged ?: onDismiss)()
                }
                .onFailure { land(MergeStep.mergeFailed(it, s)) }
            else -> {}
        }
    }
    // Its commit, state, conflicts, checks or review changed: the buttons come from the PR as it is now
    // (no "Merge anyway" once its CI passes), not from a look before. A merge under way holds.
    LaunchedEffect(PrModel.mergePrint(pr)) { step = MergeStep.afterPrChange(step, seen, pr) }
    // Words from its merge card (here or on the Mac) went to its session: a step taken before is over.
    val decisions by session.decisions.collectAsStateWithLifecycle()
    val words = MergeStep.wordsOn(decisions, pr.id)
    var wordsSeen by remember(pr.id) { mutableStateOf(words) }
    LaunchedEffect(words) {
        if (words > wordsSeen) step = MergeStep.afterWords(step)
        wordsSeen = words
    }
    val busy = step is MergeStep.Looking || step is MergeStep.Merging
    // What GitHub says makes the sheet higher, often while it still comes up: Material then leaves it where it was
    // headed before, its buttons under the screen's edge. After each change of height it goes to its place again.
    var tall by remember { mutableIntStateOf(0) }
    LaunchedEffect(tall) {
        if (tall == 0) return@LaunchedEffect
        repeat(2) { withFrameNanos { } } // its new anchors are laid out
        if (sheet.targetValue != SheetValue.Hidden) sheet.expand()
    }
    ModalBottomSheet(
        onDismissRequest = { if (step !is MergeStep.Merging) onDismiss() },
        sheetState = sheet,
        containerColor = tc.sheet,
        // The sheet has a window of its own: without this its status bar turned dark on the dark app.
        properties = ModalBottomSheetProperties(isAppearanceLightStatusBars = !tc.dark, isAppearanceLightNavigationBars = !tc.dark),
    ) {
        val shown: MergeConfirm? = MergeStep.shown(step)
        val p = shown?.pr?.takeIf { it.id.isNotBlank() } ?: pr
        // What the sheet says of the step it is in, and what can be done now: the same in both layouts.
        val new by session.newLayout.collectAsStateWithLifecycle()
        // A breaking change has its own box with every line of it: the warnings don't say it again.
        val breaks = if (new && LocalImpact.current) (p.impact ?: pr.impact)?.let { ImpactModel.breaking(it).isNotEmpty() } == true else false
        fun warned(c: MergeConfirm) = PrModel.warnings(c.pr.base.ifBlank { pr.base }, c.warnings).let { if (breaks) PrModel.withoutBreaking(it) else it }
        val says: @Composable () -> Unit = {
            when (val s = step) {
                is MergeStep.Ready -> {
                    s.note?.let { Notice(it, tc.blocked, Icons.Filled.Refresh) }
                    warned(s.confirm).forEach { Notice(PrModel.breakable(it), tc.blocked, Icons.Filled.Warning) }
                    s.confirm.needsOverride?.let { Notice(it, tc.failed, Icons.Filled.Error) }
                    s.blocked?.let { Notice(it, tc.failed, Icons.Filled.Block) }
                    val live = p.copy(fix = pr.fix ?: p.fix)
                    when (val r = resolve) {
                        is ResolveStep.Asked -> Notice(r.line, tc.accentHi, Icons.Filled.Build)
                        is ResolveStep.Failed -> Notice(r.why, tc.failed, Icons.Filled.Error)
                        else -> if (PrModel.resolveOffer(live, supported = resolveOn, step = resolve) == null) PrModel.fixLine(live)?.takeIf { PrModel.fixing(live) }?.let { Notice(it, tc.accentHi, Icons.Filled.Build) }
                    }
                }
                is MergeStep.Override -> {
                    // The second yes: the failure, and what still holds (into main, …), stay in view.
                    warned(s.confirm).forEach { Notice(PrModel.breakable(it), tc.blocked, Icons.Filled.Warning) }
                    Notice(s.confirm.needsOverride ?: "Checks fail. Merge anyway only if you know the failure is unrelated.", tc.failed, Icons.Filled.Error)
                }
                is MergeStep.Failed -> RetryCard(s.message) { step = MergeStep.Looking(s.last) }
                is MergeStep.Merged -> Notice("Merged.", tc.done, Icons.Filled.CheckCircle)
                else -> {}
            }
        }
        val does: @Composable () -> Unit = {
            when (val s = step) {
                is MergeStep.Looking -> Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = tc.accentHi, strokeWidth = 2.dp)
                    Text("  Asking GitHub where it stands…", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
                }
                is MergeStep.Ready -> {
                    // Its conflicts (or being behind): its session resolves them at the user's word; the merge stays the user's after.
                    // GitHub's answer just now, with the freshest fix known (the PR's copy here carries one asked a moment ago).
                    val offer = PrModel.resolveOffer(p.copy(fix = pr.fix ?: p.fix), supported = resolveOn, step = resolve)
                    val asking = resolve == ResolveStep.Asking
                    // Mergeable but behind its base: Bring up to date beside Merge, not in its place.
                    if (offer != null && s.blocked == null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        QuietButton(if (asking) "Asking its session…" else offer, icon = Icons.Filled.Build) { if (!asking) resolve = ResolveStep.Asking }
                    }
                    Actions(onCancel = onDismiss, cancel = if (resolve is ResolveStep.Asked) "Close" else "Cancel") {
                        if (offer != null && s.blocked != null) MergeButton(
                            if (asking) "Asking its session…" else offer, enabled = !asking, prominent = true,
                            label = "$offer: PR #${p.number}'s session resolves them, then it is yours to merge", icon = Icons.Filled.Build, modifier = it,
                        ) { resolve = ResolveStep.Asking }
                        else MergeButton(
                            "Merge into ${p.base}", enabled = s.blocked == null, prominent = true, why = s.blocked,
                            label = if (s.blocked == null) "Merge PR #${p.number} into ${p.base}" else "Merge: not possible", modifier = it,
                        ) { step = MergeStep.mergeTapped(s, System.currentTimeMillis(), it) }
                    }
                }
                is MergeStep.Override -> {
                    Text("Are the failing checks unrelated to this change?", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = tc.text, fontWeight = FontWeight.SemiBold)
                    Actions(onCancel = onDismiss, cancel = "Don't merge") {
                        MergeButton("Merge anyway: the failure is unrelated", enabled = true, prominent = true, danger = true, label = "Merge anyway: the failing checks are unrelated", modifier = it) {
                            step = MergeStep.overrideTapped(s, System.currentTimeMillis(), it)
                        }
                    }
                }
                is MergeStep.Merging -> Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = tc.accentHi, strokeWidth = 2.dp)
                    Text("  Merging into ${p.base}…", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
                }
                is MergeStep.Failed -> Actions(onCancel = onDismiss, cancel = "Close") {}
                is MergeStep.Merged -> {}
            }
        }
        if (new) Column(Modifier.fillMaxWidth().onSizeChanged { tall = it.height }.navigationBarsPadding()) {
            // What it does and what to mind first, the rest on request; what can be done stays at the bottom, under the thumb.
            Column(
                Modifier.weight(1f, fill = false).nestedScroll(OwnScroll).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // The warnings before the summary: with large letters only this much shows above the button.
                val face = FaceModel.sheet(p.title.ifBlank { pr.title }, p.number, about)
                MergeHead(p, face.head, chain)
                says()
                (p.impact ?: pr.impact)?.let { BreakingBox(it) }
                if (face.summary.isNotEmpty()) Text(face.summary, style = MaterialTheme.typography.bodyMedium, color = tc.text)
                MergeStand(p, shown, Modifier.alpha(if (busy && shown != null) 0.6f else 1f))
                MergeDetails(p, pr, shown?.method)
            }
            HorizontalDivider(color = tc.edge)
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { does() }
        } else Column(
            Modifier.fillMaxWidth().onSizeChanged { tall = it.height }.nestedScroll(OwnScroll).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 16.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            chain?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = tc.decisionInk, fontWeight = FontWeight.SemiBold) }
            Text("Merge PR #${p.number}?", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, color = tc.text, fontWeight = FontWeight.SemiBold)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(p.title.ifBlank { p.id }, style = MaterialTheme.typography.bodyMedium, color = if (about == null) tc.text else tc.muted, fontWeight = FontWeight.Medium)
                about?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = tc.text) }
            }
            Column(Modifier.alpha(if (busy && shown != null) 0.6f else 1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Fact("Repo", p.repo)
                Fact("Into", p.base, strong = PrModel.isProd(p.base))
                Fact("From", PrModel.breakable(p.head))
                PrModel.checks(p).let { (t, tone) -> Fact("Checks", t, tone = tone) }
                PrModel.mergeable(p)?.let { (t, tone) -> Fact("Conflicts", t, tone = tone) }
                shown?.let { Fact("Method", PrModel.method(it.method)) }
            }
            // Each planned check and how it stands; the missing ones are said again among the warnings below.
            // A breaking change, above the warnings, and every dependent behind a tap.
            (p.impact ?: pr.impact)?.let { i ->
                BreakingBox(i)
                DependentsList(i, pr.id)
            }
            (p.validation ?: pr.validation)?.let { v -> ChecksBlock(v.checks, v.edgeCases, real = true) }
            says()
            does()
        }
    }
}

/** What the PR does, as its card says it: into where, in plain words, and its summary. */
@Composable
private fun MergeHead(p: Pr, head: String, chain: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        chain?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = tc.decisionInk, fontWeight = FontWeight.SemiBold) }
        Text(FaceModel.into(p.number, p.base), style = MaterialTheme.typography.labelLarge, color = tc.muted)
        Text(head, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge.copy(lineHeight = 27.sp), color = tc.text, fontWeight = FontWeight.SemiBold)
    }
}

/** Its checks and its conflicts, on a line each: the two things that say whether it can go in. */
@Composable
private fun MergeStand(p: Pr, look: MergeConfirm?, modifier: Modifier = Modifier) = Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
    PrModel.stand(p, look).forEach { (text, tone) ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(toneIcon(tone), null, Modifier.size(18.dp), tint = toneColor(tone))
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium, color = if (tone == PrModel.Tone.Bad) tc.failed else tc.text)
        }
    }
}

/** The rest, closed: its name on GitHub, repo and branch, how it merges, who depends on it, and each planned check. */
@Composable
private fun MergeDetails(p: Pr, pr: Pr, method: String?) {
    var open by rememberSaveable(pr.id) { mutableStateOf(false) }
    TextButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp).offset(x = (-12).dp)) { Text(if (open) "Less ▴" else "Details ▾", color = tc.muted) }
    if (!open) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Fact("Title", p.title)
        Fact("Repo", p.repo)
        Fact("From", PrModel.breakable(p.head))
        method?.let { Fact("Method", PrModel.method(it)) }
    }
    (p.impact ?: pr.impact)?.let { DependentsList(it, pr.id) }
    (p.validation ?: pr.validation)?.let { v -> ChecksBlock(v.checks, v.edgeCases, real = true) }
}

/** "Resolve conflicts" on the merge sheet: being asked, asked (the tower's line), or why it couldn't be. */
sealed interface ResolveStep {
    data object Asking : ResolveStep
    data class Asked(val line: String) : ResolveStep
    data class Failed(val why: String) : ResolveStep
}

@Composable
private fun Fact(label: String, value: String, tone: PrModel.Tone? = null, strong: Boolean = false) {
    if (value.isBlank()) return
    // The label on the first line of its value, however many lines that takes; as wide as the text size needs.
    val density = androidx.compose.ui.platform.LocalDensity.current
    val wide = with(density) { 84.sp.toDp() }
    val icon = with(density) { 16.sp.toDp() }
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Text(label, Modifier.width(wide).alignByBaseline(), style = MaterialTheme.typography.labelLarge, color = tc.faint)
        tone?.let { Icon(toneIcon(it), null, Modifier.padding(end = 6.dp, top = icon / 5).size(icon), tint = toneColor(it)) }
        Text(
            value, Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.bodyMedium,
            color = if (tone == PrModel.Tone.Bad) tc.failed else tc.text, fontWeight = if (strong) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
private fun Notice(text: String, color: Color, icon: ImageVector) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(color.copy(alpha = 0.12f)).border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.Top,
    ) {
        Icon(icon, null, Modifier.padding(top = 1.dp).size(18.dp), tint = color)
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = tc.text)
    }
}

/** What went wrong, and Look again (a try uses its token up: a retry always starts with a fresh look). */
@Composable
private fun RetryCard(message: String, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.failed.copy(alpha = 0.10f)).border(1.dp, tc.failed.copy(alpha = 0.5f), RoundedCornerShape(18.dp))
            .padding(14.dp).semantics { liveRegion = LiveRegionMode.Assertive },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(Icons.Filled.Cancel, null, Modifier.size(20.dp), tint = tc.failed)
            Spacer(Modifier.width(10.dp))
            Column {
                Text("It didn't merge", style = MaterialTheme.typography.titleSmall, color = tc.text, fontWeight = FontWeight.SemiBold)
                Text(message, style = MaterialTheme.typography.bodyMedium, color = tc.text)
            }
        }
        QuietButton("Look again", Modifier.align(Alignment.End), icon = Icons.Filled.Refresh, onClick = onRetry)
    }
}

@Composable
private fun Actions(onCancel: () -> Unit, cancel: String = "Cancel", primary: @Composable (Modifier) -> Unit) {
    Box {
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            QuietButton(cancel, onClick = onCancel)
            primary(Modifier.weight(1f))
        }
        NotSentAbove()
    }
}
