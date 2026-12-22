package dev.herdertower.phone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.herdertower.phone.data.Link
import dev.herdertower.phone.data.TowerSession
import kotlinx.coroutines.delay

/** What the bar at the top of every screen says of a lost connection; null: nothing, all is well. */
class LinkSays(val text: String, val action: String, val repair: Boolean, val onWhy: () -> Unit, val onAct: () -> Unit)

val LocalLinkSays = compositionLocalOf<LinkSays?> { null }

/** Whether the queue is the tower's as it is now ([TowerSession.queueCurrent]): answers can be tapped. */
val LocalCurrent = compositionLocalOf { true }

/** The lost connection, on one thin line under the bar, and when what is shown is from. (Answers it moves take no tap for a moment: [DecisionHost.tookPlace].) */
@Composable
fun LinkLine(says: LinkSays?, modifier: Modifier = Modifier) {
    if (says == null) return
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).clickable(role = Role.Button, onClickLabel = "Why, and what helps", onClick = says.onWhy).heightIn(min = 48.dp).padding(start = 20.dp)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Dot(tc.idle)
                Spacer(Modifier.width(10.dp))
                Text(says.text, style = MaterialTheme.typography.bodyMedium, color = tc.text)
            }
            TextButton(onClick = says.onAct, modifier = Modifier.heightIn(min = 48.dp)) { Text(says.action, color = tc.text, fontWeight = FontWeight.SemiBold) }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(tc.edge))
    }
}

/** [LinkSays] for the link as it is, with what a tap opens: why, and what helps. */
@Composable
fun rememberLinkSays(session: TowerSession, onRepair: () -> Unit): LinkSays? {
    val link by session.link.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf(false) }
    val current by session.queueCurrent.collectAsStateWithLifecycle()
    val readAt by session.queueAt.collectAsStateWithLifecycle()
    // In both layouts: an old card stands under its time in each.
    val text = LinkModel.line(link, readAt, current)
    val notice = LinkModel.connectionNotice(link)
    // Back again: the next loss starts with its line, not with this open.
    LaunchedEffect(text == null) { if (text == null) open = false }
    // Opening the app connects within a moment: for that one the bar says the time, and nothing flashes by.
    val quiet = text != null && notice == null
    var late by remember { mutableStateOf(false) }
    LaunchedEffect(quiet) {
        late = false
        if (quiet) {
            delay(QUIET_MS)
            late = true
        }
    }
    if (text == null || quiet && !late) return null
    val repair = notice?.action == NoticeAction.Repair
    val context = LocalContext.current
    fun retry() {
        session.reconnect()
        // The phone as the voice: its service went with the giving up; back with the connect.
        if (session.voiceOn.value) dev.herdertower.phone.voice.VoiceService.start(context)
    }
    if (open) {
        CoversCards()
        val search by session.search.collectAsStateWithLifecycle()
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(if (repair) "Pair this phone again" else if (LinkModel.offGrid(link)) "No network" else if (notice == null) "Not connected yet" else "Can't reach the Mac") },
            text = {
                Text((notice?.message ?: LinkModel.NOT_YET) + (search?.takeIf { notice?.scan == true }?.let { "\n\nLooked for the Mac on this Wi-Fi at ${clock(it.atMs)}: ${it.note}." } ?: ""))
            },
            confirmButton = {
                if (repair) TextButton(onClick = { open = false; onRepair() }) { Text("Scan the QR") }
                else TextButton(onClick = { open = false; retry() }) { Text("Retry now") }
            },
            dismissButton = {
                // On a network the Mac was never seen on, a new pairing is what can help.
                if (notice?.scan == true) TextButton(onClick = { open = false; onRepair() }) { Text("Scan the QR") }
                TextButton(onClick = { open = false }) { Text("Close") }
            },
        )
    }
    // A try takes a moment: the word says it runs, so a tap is seen to do something.
    val action = if (repair) "Pair" else if (link is Link.Connecting || (link as? Link.Live)?.resuming == true) "Trying…" else "Retry"
    return LinkSays(text, action, repair, onWhy = { open = true }, onAct = { if (repair) onRepair() else retry() })
}

/** A connection that comes this soon has no line of its own. */
private const val QUIET_MS = 1_000L
