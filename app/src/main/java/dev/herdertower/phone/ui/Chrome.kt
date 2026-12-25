package dev.herdertower.phone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Workspaces
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.herdertower.phone.api.Mood

/** Opens Settings: the top bar's gear, on every screen. */
val LocalOpenSettings = staticCompositionLocalOf<() -> Unit> { {} }

/** Whether the Mac is in reach now (the stream is live). */
val LocalReach = compositionLocalOf { false }

/** The four places of the app; everything else opens from one of them. */
enum class Tab(val label: String, val icon: ImageVector) {
    Queue("Queue", Icons.Filled.Inbox),
    Spaces("Spaces", Icons.Filled.Workspaces),
    Record("Record", Icons.Filled.History),
    Shots("Shots", Icons.Filled.PhotoLibrary),
}

/**
 * A screen's top: its large title, a line under it ([strong] first, in the
 * queue's amber, when something is the user's), then Stop while the tower
 * talks, the orb (tap: mute the tower) and Settings.
 */
@Composable
fun TopBar(title: String, sub: String? = null, strong: String? = null, onBack: (() -> Unit)? = null, settings: Boolean = true, /** Large letters get a second line for [sub]. */ tall: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(start = if (onBack != null) 6.dp else 20.dp, end = 6.dp, top = 6.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) HeaderButton(Icons.AutoMirrored.Filled.ArrowBack, "Back", onClick = onBack)
        Column(Modifier.weight(1f).padding(start = if (onBack != null) 4.dp else 0.dp, end = 6.dp)) {
            Text(
                title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall, color = tc.text,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (sub != null || strong != null) {
                val ink = tc.decisionInk
                Text(
                    buildAnnotatedString {
                        if (strong != null) withStyle(SpanStyle(color = ink, fontWeight = FontWeight.SemiBold)) { append(strong) }
                        if (strong != null && !sub.isNullOrBlank()) append(" · ")
                        append(sub.orEmpty())
                    },
                    // Large letters get a second line: the end of it is often what matters ("Mac out of reach").
                    style = MaterialTheme.typography.bodyMedium, color = tc.muted, maxLines = if (tall && LocalDensity.current.fontScale > 1.2f) 2 else 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        StopSlot()
        val reach = LocalReach.current
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            MuteOrb(30.dp, status = if (reach) "Tower, Mac in reach. " else "Tower, Mac out of reach. ")
            Dot(if (reach) tc.reach else tc.idle, size = 10.dp, modifier = Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = 6.dp).border(2.dp, tc.bgTop, CircleShape))
        }
        if (settings) HeaderButton(Icons.Filled.Settings, "Settings", onClick = LocalOpenSettings.current)
    }
    LinkLine(LocalLinkSays.current)
}

/**
 * The queue's top in one line, so the card has the room: what needs the user
 * ([amber]), then the rest in a quieter voice; Stop, the orb and Settings as
 * on every screen.
 */
@Composable
fun SlimBar(title: String, amber: Boolean, rest: String) {
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 20.dp, end = 6.dp, top = 2.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        // Stop comes over the end of the words' room and takes none of it: a title that needed another line would push the open card about.
        val stop = LocalStop.current
        var room by remember { mutableIntStateOf(0) }
        Box(Modifier.weight(1f).onSizeChanged { room = it.width }, contentAlignment = Alignment.CenterStart) {
            // One line, whatever the letters: where the rest doesn't fit beside the title it is left out, for it comes and goes by itself too.
            FlowRow(Modifier.fillMaxWidth().padding(end = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically, maxLines = 1) {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, color = if (amber) tc.decisionInk else tc.text, fontWeight = FontWeight.SemiBold)
                var end by remember { mutableIntStateOf(0) }
                val under = stop.talking && end > room - with(LocalDensity.current) { 48.dp.roundToPx() }
                if (rest.isNotEmpty()) Text(rest, Modifier.onPlaced { end = it.boundsInParent().right.toInt() }.alpha(if (under) 0f else 1f), style = MaterialTheme.typography.bodyMedium, color = tc.muted)
            }
            if (stop.talking) HeaderButton(Icons.Filled.Stop, "Stop the tower talking", modifier = Modifier.align(Alignment.CenterEnd), strong = true, onClick = stop.onStop)
        }
        val reach = LocalReach.current
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            MuteOrb(30.dp, status = if (reach) "Tower, Mac in reach. " else "Tower, Mac out of reach. ")
            Dot(if (reach) tc.reach else tc.idle, size = 10.dp, modifier = Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = 6.dp).border(2.dp, tc.bgTop, CircleShape))
        }
        HeaderButton(Icons.Filled.Settings, "Settings", onClick = LocalOpenSettings.current)
    }
    // The pairing gone has its own card on the queue.
    LinkLine(LocalLinkSays.current?.takeIf { !it.repair })
}

/** The number itself, as the header says it: "9+" beside "45 need you" is a puzzle. */
internal fun countWords(n: Int): String = if (n > 99) "99+" else "$n"

/** The four tabs; the queue's carries how many decisions wait, in amber. */
@Composable
fun BottomNav(current: Tab, waiting: Int, onTab: (Tab) -> Unit) {
    val edge = tc.edge
    Row(
        Modifier.fillMaxWidth().drawBehind { drawLine(edge, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f) }.navigationBarsPadding(),
    ) {
        Tab.entries.forEach { t ->
            val on = t == current
            val count = if (t == Tab.Queue) waiting else 0
            Column(
                Modifier.weight(1f).heightIn(min = 60.dp)
                    .clickable(role = Role.Tab, onClickLabel = t.label) { onTab(t) }
                    .semantics {
                        selected = on
                        contentDescription = if (count > 0) "${t.label}, $count need you" else t.label
                    }
                    .padding(top = 8.dp, bottom = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Box(Modifier.size(width = 44.dp, height = 24.dp)) {
                    Icon(t.icon, null, Modifier.align(Alignment.Center).size(22.dp), tint = if (on) tc.text else tc.faint)
                    if (count > 0) Box(
                        Modifier.align(Alignment.TopEnd).heightIn(min = 16.dp).widthIn(min = 16.dp).clip(CircleShape).background(tc.decision).padding(horizontal = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(countWords(count), style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp), color = tc.onDecision, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
                Text(t.label, style = MaterialTheme.typography.labelMedium, color = if (on) tc.text else tc.faint, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal, maxLines = 1)
            }
        }
    }
}

/** A section's small heading ("SESSIONS", "BETWEEN SESSIONS · 33 MESSAGES"). */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(), modifier.padding(start = 4.dp, top = 6.dp).semantics { heading() },
        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp), fontWeight = FontWeight.SemiBold, color = tc.faint,
    )
}

/**
 * A large answer: one tap. The [primary] one is the tower's pick, in amber;
 * [why] says in a line why one would choose it. While it's on its way
 * ([busy]) it turns, where it was tapped.
 */
@Composable
fun BigAnswer(label: String, primary: Boolean, modifier: Modifier = Modifier, why: String = "", /** What it sends beyond its words. */ sends: String = "", enabled: Boolean = true, busy: Boolean = false, onClick: (Long) -> Unit) {
    val still = rememberStill(Triple(label, why, sends), enabled)
    val shape = if (why.isBlank() && sends.isBlank()) CircleShape else RoundedCornerShape(20.dp)
    val fg = when {
        !enabled -> tc.faint
        primary -> tc.onDecision
        else -> tc.text
    }
    Row(
        modifier.still(still).fillMaxWidth().heightIn(min = 54.dp).clip(shape)
            .then(if (primary && enabled) Modifier.background(tc.decision) else Modifier.border(1.dp, tc.edge, shape))
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = still.tap(onClick))
            .semantics { if (!enabled) disabled() }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleMedium, color = fg, fontWeight = FontWeight.SemiBold)
            if (sends.isNotBlank()) Text(sends, style = MaterialTheme.typography.bodySmall, color = if (primary && enabled) tc.onDecision else tc.muted)
            if (why.isNotBlank()) Text(why, style = MaterialTheme.typography.bodySmall, color = if (primary && enabled) tc.onDecision.copy(alpha = 0.85f) else tc.muted)
        }
        if (busy) CircularProgressIndicator(Modifier.padding(start = 12.dp).size(20.dp), strokeWidth = 2.dp, color = fg)
    }
}

/** A pill button: amber when it's the screen's one action ([primary]), outlined otherwise. */
@Composable
fun PillButton(
    text: String, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true, icon: ImageVector? = null,
    /** In as many lines as it takes: for an answer, which goes out in full and has to be read in full. */
    whole: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = if (whole) RoundedCornerShape(24.dp) else CircleShape
    val fg = when {
        !enabled -> tc.faint
        primary -> tc.onMain
        else -> tc.text
    }
    Row(
        modifier.heightIn(min = 48.dp).clip(shape)
            .then(if (primary && enabled) Modifier.background(tc.main) else Modifier.border(1.dp, tc.edge, shape))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { if (!enabled) disabled() }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        icon?.let {
            Icon(it, null, Modifier.size(18.dp), tint = fg)
            Spacer(Modifier.width(6.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, color = fg, fontWeight = FontWeight.SemiBold, maxLines = if (whole) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
    }
}

/** One of a few choices side by side ("Phone", "Mac"): the chosen one filled. */
@Composable
fun Toggle(text: String, on: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 44.dp).clip(CircleShape)
            .then(if (on) Modifier.background(tc.talk) else Modifier.border(1.dp, tc.edge, CircleShape))
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics { selected = on }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, color = if (on) tc.onTalk else if (enabled) tc.muted else tc.faint, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** A small outlined label on a card ("Production data", "Finished"). */
@Composable
fun Tag(text: String, color: Color = tc.decisionInk, modifier: Modifier = Modifier) {
    Text(
        text, modifier.clip(CircleShape).border(1.dp, color.copy(alpha = 0.8f), CircleShape).padding(horizontal = 8.dp, vertical = 1.dp),
        style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/**
 * [EmptyBox] for a list the Mac fills: [text] when it says there is nothing.
 * Out of reach the phone can't know that, and says so instead: [what] shows
 * when the Mac is back.
 */
@Composable
fun NothingHere(text: String, what: String, modifier: Modifier = Modifier) =
    EmptyBox(if (LocalReach.current) text else "$what when the Mac can be reached again.", modifier)

/** A quiet box with a dashed edge: "Nothing needs you." */
@Composable
fun EmptyBox(text: String, modifier: Modifier = Modifier) {
    val edge = tc.edge
    Box(
        modifier.fillMaxWidth().drawBehind {
            drawRoundRect(
                edge, style = Stroke(width = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(20.dp.toPx()),
            )
        }.padding(16.dp),
    ) { Text(text, style = MaterialTheme.typography.bodyLarge, color = tc.muted) }
}

/** A card as the design's: rounded, edged, a little lighter than the background. */
@Composable
fun Card(modifier: Modifier = Modifier, strong: Boolean = false, onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier.fillMaxWidth().clip(shape)
            .background(if (strong) tc.card.copy(alpha = (tc.card.alpha * 1.7f).coerceAtMost(1f)) else tc.card)
            .border(if (strong) 1.5.dp else 1.dp, if (strong) tc.decisionInk.copy(alpha = 0.55f) else tc.edge, shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(16.dp),
    ) { content() }
}

/**
 * How a space stands, as a small round sign: an amber number when it needs
 * the user (outlined when its decisions are muted), a dot while it works, a
 * tick when it's done or ready to close, a ring otherwise.
 */
@Composable
fun MoodGlyph(mood: Mood, needs: Int = 0, muted: Boolean = false, modifier: Modifier = Modifier) {
    // Round for a digit; wider for more, and with large letters.
    Box(modifier.heightIn(min = 24.dp).widthIn(min = 24.dp), contentAlignment = Alignment.Center) {
        when (mood) {
            Mood.Needs -> Box(
                Modifier.heightIn(min = 24.dp).widthIn(min = 24.dp).clip(CircleShape).then(if (muted) Modifier.border(1.5.dp, tc.decisionInk, CircleShape) else Modifier.background(tc.decision)).padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(countWords(needs), style = MaterialTheme.typography.labelMedium, color = if (muted) tc.decisionInk else tc.onDecision, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
            Mood.Working -> Dot(tc.live, size = 10.dp)
            Mood.Ready, Mood.Done -> Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = tc.ok)
            Mood.Idle, Mood.Quiet -> Box(Modifier.size(10.dp).border(1.5.dp, tc.faint, CircleShape))
        }
    }
}

/** A row's two lines beside its sign: a name with a word at the right, and a line under them. */
@Composable
fun SignRow(
    sign: @Composable () -> Unit, name: String, right: String, sub: String, modifier: Modifier = Modifier, mono: String? = null, note: String? = null,
    onClick: (() -> Unit)? = null,
    /** The line under the name in a colour of its own (a working session's progress: cyan, amber once quiet). */
    subColor: Color? = null,
) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.padding(top = 1.dp)) { sign() }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = tc.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (right.isNotBlank()) Text(right, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelMedium, color = tc.faint, maxLines = 1)
            }
            if (sub.isNotBlank()) Text(sub, style = MaterialTheme.typography.bodyMedium, color = subColor ?: tc.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!mono.isNullOrBlank()) Text(mono, style = MaterialTheme.typography.labelSmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace), color = tc.faint, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!note.isNullOrBlank()) Text(note, style = MaterialTheme.typography.labelMedium, color = tc.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
