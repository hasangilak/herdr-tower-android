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

/** What became of a card, in the words the Mac says too. */
object ReceiptModel {
    /**
     * In a line, and whether it was done on this phone. In this order: what
     * the phone knows itself ([said]: the answer given here, [here]: what
     * else was done here), where the card is now ([there]: on hold, in a
     * muted space, its answer going in), what the tower says closed it
     * ([over]; an older tower doesn't).
     */
    fun became(d: Decision, said: String?, here: String?, there: Decision?, over: Decision?, merged: Boolean): Pair<String, Boolean> {
        if (said != null) return with("You answered", said) to true
        if (here != null) return here to true
        if (there?.held == true) return "On hold" to false
        if (there?.yours == true) return (if (there.muted) "Its space is muted now" else "Not in this list any more") to false
        if (d.kind == "merge" && merged) return "Merged" to false
        val how = there ?: over ?: return "Not open any more" to false
        return when (how.state) {
            "dismissed" -> "Put away"
            "answered", "answering" -> with(
                when {
                    how.by == "mac" -> "Answered on your Mac"
                    how.by.startsWith("phone") -> "Answered on a phone"
                    how.by.startsWith("tower") -> "The tower answered"
                    else -> "Answered"
                }, how.answer,
            )
            else -> if (d.kind == "merge") "Not ready to merge any more" else "Not needed any more"
        } to false
    }

    private fun with(who: String, answer: String): String = answer.trim().replace(Regex("\\s+"), " ").let { if (it.isEmpty()) who else "$who: $it" }
}

/**
 * The place where a card stands open. When that card is over, its place says
 * for a moment what became of it, exactly as high as it was, and only then the
 * next one comes: otherwise that one would slide under a finger that was
 * already on its way.
 */
class Place(private val clock: () -> Long = SystemClock::uptimeMillis) {
    /** A card that was open here and is over; [own]: by what the user did on this phone, so they need less time to see it. */
    class Gone(val d: Decision, val high: Int, val since: Long, val own: Boolean) {
        val ms: Long get() = if (own) HERE_MS else ELSEWHERE_MS
    }

    private var open: Decision? = null
    private var openedAt = 0L
    private var gone: Gone? = null

    private val highs = HashMap<String, Int>()

    /** The open card's height now. */
    var high = 0

    /**
     * So high at least while Undo for [answered] is on offer: its line stands
     * beside this place, and a lower card (or none) would move it away from a
     * finger that is on its way to it.
     */
    fun keeps(answered: String?): Int = highs[answered] ?: 0

    /**
     * What stands here: null: [focus], the next card (or none). [current]:
     * the queue was read in this connection. [picked]: the user asked for
     * [focus] themselves. [isOpen]: a card is in the queue still, or again.
     */
    fun turn(focus: Decision?, current: Boolean, picked: Boolean, isOpen: (String) -> Boolean, own: (Decision) -> Boolean): Gone? {
        val now = clock()
        gone?.let { if (picked || isOpen(it.d.id) || now - it.since >= it.ms) gone = null }
        val was = open
        // Seen for a moment first: one that went while the app was away, or that nobody had time to read, is no news.
        if (gone == null && was != null && was.id != focus?.id && !picked && !isOpen(was.id) && now - openedAt >= STILL_MS) {
            gone = Gone(was, high, now, own(was))
            highs[was.id] = high
        }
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
        const val HERE_MS = 500L
        const val ELSEWHERE_MS = 1_500L
    }
}

/** [Place.turn] for the cards of [waiting], drawn anew when its time is up. */
@Composable
fun Place.now(session: TowerSession, waiting: List<Decision>, focus: Decision?, picked: String?): Place.Gone? {
    var turn by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { leave() }
    val gone = turn.let { turn(focus, LocalCurrent.current, picked != null && focus?.id == picked, isOpen = { id -> waiting.any { it.id == id } }, own = { session.became(it, false, null).second }) }
    LaunchedEffect(gone) {
        if (gone == null) return@LaunchedEffect
        delay(gone.ms - (SystemClock.uptimeMillis() - gone.since) + 10)
        turn++
    }
    return gone
}

private fun TowerSession.became(d: Decision, merged: Boolean, over: Decision?) = ReceiptModel.became(d, saidHere(d.id), didHere(d.id) ?: "Merged".takeIf { mergedHere(d) }, stands(d.id), over, merged)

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
    val line = session.became(d, d.prs.isNotEmpty() && d.prs.all { known[it.key]?.state == "merged" }, over.firstOrNull { it.id == d.id }).first
    val shape = RoundedCornerShape(22.dp)
    Column(
        modifier.fillMaxWidth().height(with(LocalDensity.current) { gone.high.toDp() }).clip(shape).background(tc.card).border(1.dp, tc.edge, shape).padding(horizontal = 16.dp)
            // An answer given here is said by its own line, the one with Undo.
            .semantics(mergeDescendants = true) { if (!gone.own) liveRegion = LiveRegionMode.Polite },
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
