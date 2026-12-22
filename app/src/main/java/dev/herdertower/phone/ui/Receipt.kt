package dev.herdertower.phone.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.data.TowerSession
import kotlinx.coroutines.delay

/** What became of a card that was settled somewhere else, in the words the Mac says too. */
object ReceiptModel {
    /**
     * In this order: where the card is now ([there]: on hold, in a muted
     * space, its answer going in), then what the tower says closed it
     * ([over]; an older tower doesn't).
     */
    fun became(d: Decision, there: Decision?, over: Decision?, merged: Boolean): String {
        if (there?.held == true) return "On hold"
        if (there?.yours == true) return if (there.muted) "Its space is muted now" else "Not in this list any more"
        if (d.kind == "merge" && merged) return "Merged"
        val how = there ?: over ?: return "Not open any more"
        return when (how.state) {
            "dismissed" -> "Put away"
            "answered", "answering" -> with(
                when {
                    how.by == "mac" -> "Answered on your Mac"
                    how.by.startsWith("phone") -> "Answered on a phone"
                    how.by.startsWith("tower") -> "The tower answered"
                    // By nobody yet: words typed on it are being read, and may turn out to be a question.
                    how.state == "answering" -> "Being answered"
                    else -> "Answered"
                }, how.answer,
            )
            else -> if (d.kind == "merge") "Not ready to merge any more" else "Not needed any more"
        }
    }

    private fun with(who: String, answer: String): String = answer.trim().replace(Regex("\\s+"), " ").let { if (it.isEmpty()) who else "$who: $it" }
}

/**
 * The place where a card stands open. When that card is settled somewhere
 * else, its place says for a moment what became of it, exactly as high as it
 * was, and only then the next one comes: the user was reading it, and a
 * finger may be on its way to it. After what the user did here themselves the
 * next one stands there at once: they know what it was, and its line with
 * Undo says it.
 */
class Place(private val clock: () -> Long = SystemClock::uptimeMillis) {
    /** A card that was open here and was settled somewhere else. */
    class Gone(val d: Decision, val high: Int, val since: Long)

    private var open: Decision? = null
    private var openedAt = 0L
    private var gone: Gone? = null

    private var least = 0
    private var leastFor: String? = null

    /** The open card's height now. */
    var high = 0

    /**
     * So high at least while Undo for [answered] is on offer: its line stands
     * beside this place, and when the card there is settled somewhere else, a
     * lower one (or none) would move it away from a finger on its way to it.
     */
    fun keeps(answered: String?): Int {
        if (answered != leastFor) least = 0
        leastFor = answered
        if (answered != null) gone?.let { least = maxOf(least, it.high) }
        return least
    }

    /**
     * What stands here: null: [focus], the next card (or none). [current]:
     * the queue was read in this connection. [picked]: the user asked for
     * [focus] themselves. [isOpen]: a card is in the queue still, or again.
     * [own]: it is over by what the user did here; that can turn out only
     * after the tower took it off.
     */
    fun turn(focus: Decision?, current: Boolean, picked: Boolean, isOpen: (String) -> Boolean, own: (Decision) -> Boolean): Gone? {
        val now = clock()
        gone?.let { if (picked || isOpen(it.d.id) || own(it.d) || now - it.since >= SAID_MS) gone = null }
        val was = open
        // Seen for a moment first: one that went while the app was away, or that nobody had time to read, is no news.
        if (gone == null && was != null && was.id != focus?.id && !picked && !isOpen(was.id) && !own(was) && now - openedAt >= STILL_MS) gone = Gone(was, high, now)
        val shown = focus.takeIf { current && gone == null }
        if (shown == null || shown.id != open?.id) openedAt = now
        open = shown
        return gone
    }

    /** The user looks at something else: whatever happens to the card meanwhile, the next one simply stands there. */
    fun leave() {
        open = null
        gone = null
    }

    companion object {
        const val SAID_MS = 1_500L
    }
}

/** [Place.turn] for the cards of [waiting], drawn anew when its time is up. */
@Composable
fun Place.now(session: TowerSession, waiting: List<Decision>, focus: Decision?, picked: String?): Place.Gone? {
    var turn by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { leave() }
    val gone = turn.let { turn(focus, LocalCurrent.current, picked != null && focus?.id == picked, isOpen = { id -> waiting.any { it.id == id } }, own = session::overHere) }
    LaunchedEffect(gone) {
        if (gone == null) return@LaunchedEffect
        delay(Place.SAID_MS - (SystemClock.uptimeMillis() - gone.since) + 10)
        turn++
    }
    return gone
}

/** The least height of [place]: [Place.keeps]. */
@Composable
fun Modifier.keeping(place: Place, held: TowerSession.HeldAnswer?): Modifier =
    heightIn(min = with(LocalDensity.current) { place.keeps(held?.takeIf { !it.going }?.decision?.id).toDp() })

/** What became of the card that stood here. Nothing on it can be pressed. */
@Composable
fun Receipt(gone: Place.Gone, session: TowerSession, host: DecisionHost, modifier: Modifier = Modifier) {
    val over by session.over.collectAsStateWithLifecycle()
    val known by host.prs.collectAsStateWithLifecycle()
    val d = gone.d
    val line = ReceiptModel.became(d, session.stands(d.id), over.firstOrNull { it.id == d.id }, merged = d.prs.isNotEmpty() && d.prs.all { known[it.key]?.state == "merged" })
    val shape = RoundedCornerShape(22.dp)
    Column(
        modifier.fillMaxWidth().height(with(LocalDensity.current) { gone.high.toDp() }).clip(shape).background(tc.card).border(1.dp, tc.edge, shape).padding(horizontal = 16.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Row {
            Icon(Icons.Filled.Check, null, Modifier.padding(top = 2.dp).size(20.dp), tint = tc.ok)
            Spacer(Modifier.width(8.dp))
            Text(line, style = MaterialTheme.typography.bodyLarge, color = tc.text, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text(FaceModel.face(d).head, Modifier.padding(start = 28.dp), style = MaterialTheme.typography.bodyMedium, color = tc.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
