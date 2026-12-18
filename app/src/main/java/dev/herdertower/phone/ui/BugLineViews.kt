package dev.herdertower.phone.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardDoubleArrowUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.herdertower.phone.api.BugLine
import dev.herdertower.phone.api.FindingMove
import dev.herdertower.phone.api.TowerApiException
import dev.herdertower.phone.api.WaitingFinding
import dev.herdertower.phone.data.TowerSession
import kotlinx.coroutines.launch

/** What the bug spaces' line says, in words: as the Mac's panel says it (herder-tower `orb/model.rs`, `BugLine`). */
object BugLineModel {
    /** "Waiting for a bug space · 3", "… · paused"; "Bug queue · paused" with nothing in line. */
    fun head(line: BugLine): String = when {
        line.paused && line.queued.isEmpty() -> "Bug queue · paused"
        line.paused -> "Waiting for a bug space · ${line.queued.size} · paused"
        else -> "Waiting for a bug space · ${line.queued.size}"
    }

    /** The line's button: Play while it is paused, else Pause. */
    fun toggle(line: BugLine): String = if (line.paused) "Play" else "Pause"

    /** "5 at work, at most 4": how full the bug spaces are. */
    fun room(line: BugLine): String = if (line.cap == 0L) "${line.atWork} at work, no cap" else "${line.atWork} at work, at most ${line.cap}"

    /** Why they wait: paused (and what still holds it after Play), the tower's reason none opens now, or that the first opens soon. */
    fun why(line: BugLine): String = if (line.paused) {
        line.roomFull?.takeIf { it.isNotBlank() }
            ?.let { "Paused: no bug space opens by itself until you press Play. After that it still waits: $it." }
            ?: "Paused: no bug space opens by itself until you press Play. Bug spaces at work go on."
    } else line.full?.takeIf { it.isNotBlank() }
        ?.let { "${it.replaceFirstChar { c -> c.uppercase() }}. Each opens by itself, first first, when a bug space closes, goes quiet or ready." }
        ?: "${room(line)}: the first opens at the tower's next look."

    /** "from checkout · f12 · waiting 14m · found 2× more". */
    fun row(q: WaitingFinding, now: Long): String = buildList {
        if (q.space.isNotBlank()) add("from ${q.space}")
        add(q.id)
        val mins = ((now - q.queuedAt).coerceAtLeast(0)) / 60_000
        add(
            when {
                mins == 0L -> "just now"
                mins < 60 -> "waiting ${mins}m"
                mins < 24 * 60 -> "waiting ${mins / 60}h ${mins % 60}m"
                else -> "waiting ${mins / (24 * 60)}d"
            },
        )
        if (q.again > 0) add("found ${q.again}× more")
    }.joinToString(" · ")

    /** Why its space didn't open, when it didn't: once, or so often its turn waits for First. Null: nothing went wrong. */
    fun trouble(q: WaitingFinding): String? = when {
        q.stuck && q.error.isNotBlank() -> "Didn't open three times, so it waits for First: ${q.error}"
        q.stuck -> "Didn't open three times, so it waits for First."
        q.error.isNotBlank() -> "Didn't open last time: ${q.error}"
        else -> null
    }

    /** First, for one not first already, or one whose turn is skipped until it is bumped. */
    fun showsFirst(q: WaitingFinding): Boolean = q.place > 1 || q.stuck

    /** What the snackbar says once the tower took it. */
    fun moved(move: FindingMove, q: WaitingFinding): String = when (move) {
        FindingMove.First -> "${q.id} is first in line: its space opens next."
        FindingMove.Drop -> "Dropped ${q.id}: its space won't open. `tower finding bump ${q.id}` on the Mac brings it back."
    }

    /** What the snackbar says once the tower paused or played the line. */
    fun pausedSaid(paused: Boolean): String =
        if (paused) "Bug queue paused: no bug space opens by itself until you press Play." else "Bug queue plays again: the first opens at the tower's next look."

    /** Why Pause or Play didn't take. */
    fun pauseFailed(pause: Boolean, e: Throwable): String = when {
        e is TowerApiException && e.status == 404 -> "This tower can't pause its bug queue yet: update the tower on the Mac."
        else -> "Couldn't ${if (pause) "pause" else "play"} the bug queue: ${TowerSession.describe(e)}"
    }

    /** Why it didn't move. */
    fun failed(q: WaitingFinding, e: Throwable): String = when {
        e is TowerApiException && e.code == "no_finding" -> "The tower doesn't know ${q.id} any more."
        e is TowerApiException && e.code == "not_in_line" -> "${q.id} isn't in line any more: its space opened, or it was dropped."
        e is TowerApiException && e.code == "bad_finding" -> "The tower didn't take ${q.id} as a finding's id."
        else -> "Couldn't move ${q.id}: ${TowerSession.describe(e)}"
    }
}

/**
 * The bugs waiting in line for a space of their own, under the spaces: why
 * they wait, then each with its number, what it is, where it was found, how
 * long it has waited, why its space didn't open (if it didn't), and First,
 * Drop and its write-up; Pause or Play for the whole line. Nothing when
 * nothing waits and it plays.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BugLineSection(session: TowerSession, line: BugLine, now: Long, modifier: Modifier = Modifier) {
    if (line.queued.isEmpty() && !line.paused) return
    val scope = rememberCoroutineScope()
    val snack = LocalSnack.current
    val context = LocalContext.current
    // The findings whose First or Drop is on its way: their buttons wait.
    var moving by remember { mutableStateOf(setOf<String>()) }
    fun move(q: WaitingFinding, how: FindingMove) {
        if (q.id in moving) return
        moving = moving + q.id
        scope.launch {
            session.moveFinding(q.id, how)
                .onSuccess { snack(BugLineModel.moved(how, q)) }
                .onFailure { snack(BugLineModel.failed(q, it)) }
            moving = moving - q.id
        }
    }
    // Pause or Play on its way: the button waits.
    var pausing by remember { mutableStateOf(false) }
    fun toggle() {
        if (pausing) return
        pausing = true
        val pause = !line.paused
        scope.launch {
            session.pauseQueue(pause)
                .onSuccess { snack(BugLineModel.pausedSaid(it.paused)) }
                .onFailure { snack(BugLineModel.pauseFailed(pause, it)) }
            pausing = false
        }
    }
    Column(modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 14.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(BugLineModel.head(line), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.labelLarge, color = tc.muted, fontWeight = FontWeight.SemiBold)
            PillButton(
                BugLineModel.toggle(line),
                primary = line.paused,
                enabled = !pausing,
                icon = if (line.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
            ) { toggle() }
        }
        Text(BugLineModel.why(line), style = MaterialTheme.typography.bodySmall, color = tc.faint)
        line.queued.forEach { q ->
            val busy = q.id in moving
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                Box(
                    Modifier.padding(top = 1.dp).size(26.dp).border(1.5.dp, tc.edge, CircleShape).semantics { contentDescription = "Number ${q.place} in line" },
                    contentAlignment = Alignment.Center,
                ) { Text("${q.place}", style = MaterialTheme.typography.labelMedium, color = tc.muted) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(q.title.ifBlank { q.id }, style = MaterialTheme.typography.bodyLarge, color = tc.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(BugLineModel.row(q, now), style = MaterialTheme.typography.bodySmall, color = tc.faint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    BugLineModel.trouble(q)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (q.stuck) tc.decisionInk else tc.faint, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                    FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (BugLineModel.showsFirst(q)) PillButton("First", enabled = !busy, icon = Icons.Filled.KeyboardDoubleArrowUp) { move(q, FindingMove.First) }
                        PillButton("Drop", enabled = !busy, icon = Icons.Filled.Close) { move(q, FindingMove.Drop) }
                        if (q.url.isNotBlank()) PillButton("Write-up", icon = Icons.AutoMirrored.Filled.OpenInNew) {
                            if (!openLink(context, q.url)) snack("Couldn't open its write-up.")
                        }
                    }
                }
            }
        }
    }
}
