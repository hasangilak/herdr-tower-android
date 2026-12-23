package dev.herdertower.phone.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlinx.coroutines.delay

/** How long an answer must have stood where it is before a press on it counts. The tower asks for the same (its refusal names `need_ms`). */
const val STILL_MS = 700L

/** Why a press on an answer didn't count, in the words the Mac says too. */
enum class NotSent(val words: String) {
    Came("Not sent: the card had only just come up. Please look and tap again."),
    Moved("Not sent: the card moved under your finger. Please look and tap again."),
    Changed("Not sent: this card had changed. Please look and tap again."),
    Cut("Not sent: only a part of this answer is in view. Scroll to it and tap again."),
}

/** What a press on an answer comes to: it counts, and the answer had stood still for [Counts.ms] when the finger came down; or it doesn't. */
sealed interface Press {
    data class Counts(val ms: Long) : Press
    data class Not(val why: NotSent) : Press
}

/**
 * One answer on the screen: since when it stands where it is and says what it
 * says. A finger aims at what it saw a moment ago. So a press counts only for
 * what was under it when it came down, when that had stood still for
 * [STILL_MS] and nothing changed before it went up. Whatever moved it (a new
 * card, a reply above it, words that came late, a menu that closed) needs no
 * list of causes: the answer itself is watched. Only the user's own scroll is
 * no movement: they see where it goes. It excuses as much as it scrolled, so
 * a reply that comes in above during a scroll still counts as one.
 */
class Still(private val stage: Stage = Stage, /** So much of a tall answer in view is enough to aim at (px). */ private val finger: Int = Int.MAX_VALUE, /** It stands in a text that scrolls by itself. */ private val inText: Boolean = false, private val clock: () -> Long = SystemClock::uptimeMillis) {
    private var card: Any? = null
    private var says: Any? = null
    private var on: Boolean? = null
    private var x = 0
    private var y = 0
    private var placed = false
    private var told = stage.told
    private var whole = true
    private var since = clock()
    private var why = NotSent.Came
    private var changes = 0
    private var down: Down? = null

    private class Down(val changes: Int, val stood: Press, var lifted: Long? = null)

    /** Since when nothing covers it. */
    val clearAt: Long get() = stage.clearAt

    /** Told whenever its own time starts again. */
    var onAgain: (() -> Unit)? = null

    /** So long until a press counts. */
    fun left(): Long = (STILL_MS - (clock() - maxOf(since, stage.clearAt))).coerceAtLeast(0)

    private fun again(cause: NotSent) {
        // One that is still finding its place and its words only just came up: that is the truer reason.
        if (why != NotSent.Came || clock() - since >= STILL_MS) why = cause
        since = clock()
        changes++
        onAgain?.invoke()
    }

    /** It is an answer to [card] (what it asks now), says [says], and can be tapped ([on]) or not. */
    fun shows(card: Any?, says: Any?, on: Boolean) {
        // One that can be tapped again (the queue was read anew) is like one that came up.
        if (this.on == null || on != this.on) again(NotSent.Came)
        else if (card != this.card || says != this.says) again(NotSent.Changed)
        this.card = card
        this.says = says
        this.on = on
    }

    /** It stands at [x], [y] now, with [inView] of its [height] on the screen. */
    fun stands(x: Int, y: Int, height: Int, inView: Int) {
        // With large letters, or beside the keyboard, a long answer can be taller than what there is to see: half of it would never be in view.
        whole = height <= 0 || inView * 2 >= height || inView >= finger
        val own = stage.scrolledSince(told, clock(), inText)
        told = stage.told
        if (placed && abs(x - this.x) <= SLOP && abs(y - this.y) <= SLOP) {
            // A small step of the user's own scroll goes along, or the next one would be measured from before it.
            if (own.start < own.endInclusive && (y - this.y).toFloat() in (own.start - 1)..(own.endInclusive + 1)) this.y = y
            return
        }
        if (placed && (abs(x - this.x) > SLOP || (y - this.y).toFloat() !in (own.start - SLOP)..(own.endInclusive + SLOP))) again(NotSent.Moved)
        this.x = x
        this.y = y
        placed = true
    }

    private fun stood(): Press {
        val from = maxOf(since, stage.clearAt)
        val ms = clock() - from
        return if (ms < STILL_MS) Press.Not(if (from == since) why else NotSent.Came) else if (!whole) Press.Not(NotSent.Cut) else Press.Counts(ms)
    }

    /** A finger came down on it: what it found is what counts. */
    fun down() {
        down = Down(changes, stood())
    }

    fun lifted() {
        down?.lifted = clock()
    }

    /** It was pressed: by the finger that came down before, or without one (TalkBack, a keyboard). */
    fun press(): Press {
        val d = down?.takeIf { d -> d.lifted.let { it == null || clock() - it < LIFTED_MS } }
        down = null
        return when {
            d == null -> stood()
            changes != d.changes -> Press.Not(why)
            else -> d.stood
        }
    }

    companion object {
        /** Rounding, no movement. */
        private const val SLOP = 3
        /** The press is told right after the finger went up; later than this it is another one. */
        private const val LIFTED_MS = 150L
    }
}

/** What happens to the whole screen the answers stand on. */
open class Stage {
    /** Since when nothing covers the answers: a menu or dialog closed, the app came to the front. */
    var clearAt by mutableLongStateOf(-STILL_MS)
        private set
    /** A step of the user's scroll: how far (down is more than 0) lists took it, and how much of that a text took that scrolls by itself. */
    private class Step(val n: Int, val at: Long, var all: Float, var text: Float = 0f)
    private val steps = ArrayDeque<Step>()
    /** The number of the last step: each excuses a move once. */
    var told = 0
        private set

    fun cleared(now: Long = SystemClock.uptimeMillis()) {
        clearAt = now
    }

    /** The user's finger (or its fling) scrolls by [dy]. Told before a list takes it: one may be laid out at once. */
    fun scrolled(dy: Float, now: Long = SystemClock.uptimeMillis()) {
        while (steps.isNotEmpty() && now - steps.first().at >= SCROLL_MS) steps.removeFirst()
        steps.addLast(Step(++told, now, dy))
    }

    /** What the lists took of the last step, and [text] of that a text the answers don't stand in: what nobody took (at the end) moved nothing. */
    fun took(all: Float, text: Float) {
        steps.lastOrNull()?.let {
            it.all = all
            it.text = text
        }
    }

    /** How far up and down that can have moved an answer since step [n]; [inText]: one that stands in the text. */
    fun scrolledSince(n: Int, now: Long, inText: Boolean = false): ClosedFloatingPointRange<Float> {
        val by = steps.filter { it.n > n && now - it.at < SCROLL_MS }.map { if (inText) it.all else it.all - it.text }
        return by.filter { it < 0 }.sum()..by.filter { it > 0 }.sum()
    }

    companion object : Stage() {
        /** Some frames: a scroll is told right before what it moves. */
        private const val SCROLL_MS = 50L
    }
}

/** At the root of the app: hears every scroll of the user's own, in whatever list, and takes none of it. (The app's own scrolling doesn't come by here.) */
object OwnScroll : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        Stage.scrolled(available.y)
        TextScroll.took = 0f // one in a sheet of its own is never asked for it
        return Offset.Zero
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        Stage.took(consumed.y, TextScroll.took)
        TextScroll.took = 0f
        return Offset.Zero
    }
}

/** On a text that scrolls by itself beside or above the answers: what it takes doesn't move them. */
object TextScroll : NestedScrollConnection {
    internal var took = 0f

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        took = consumed.y
        return Offset.Zero
    }
}

/** Whether this stands in such a text and goes along with it (what a PR's session can do, on a card for several). */
val LocalInText = compositionLocalOf { false }

/** What the card around it asks now: with another question, an answer that looks the same is another one. */
val LocalAsks = compositionLocalOf<Any?> { null }

/** Where a card says that a press didn't count: a place that is free, so that saying it moves nothing. Without one the line at the bottom does. */
val LocalNotSent = compositionLocalOf<((String) -> Unit)?> { null }

@Composable
fun rememberStill(says: Any?, on: Boolean = true): Still {
    val finger = with(LocalDensity.current) { 48.dp.roundToPx() }
    val inText = LocalInText.current
    val still = remember(finger) { Still(finger = finger, inText = inText) }
    val asks = LocalAsks.current
    SideEffect { still.shows(asks, says, on) }
    return still
}

/** Whether a press on it counts by now: until then it is drawn paler ([WAITS]). */
@Composable
fun Still.ready(): Boolean {
    var turn by remember(this) { mutableIntStateOf(0) }
    var ready by remember(this) { mutableStateOf(false) }
    DisposableEffect(this) {
        onAgain = { turn++ }
        onDispose { onAgain = null }
    }
    LaunchedEffect(this, turn, clearAt) {
        ready = false
        delay(left())
        ready = true
    }
    return ready
}

/** How strong an answer is drawn that doesn't take a press yet. Its words must still be read easily. */
const val WAITS = 0.8f

/** Watches where the answer stands and when a finger comes down on it. Before `clickable`, with [tap] as its click. */
fun Modifier.still(still: Still): Modifier = this
    .onGloballyPositioned { val p = it.positionInWindow(); still.stands(p.x.toInt(), p.y.toInt(), it.size.height, it.boundsInWindow().height.toInt()) }
    .pointerInput(still) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            still.down()
            do { val e = awaitPointerEvent(PointerEventPass.Final) } while (e.changes.any { it.pressed })
            still.lifted()
        }
    }

/** Why a press didn't count on a button that sends no answer. */
const val JUST_HERE = "That button had only just come up. Please look and tap again."

/**
 * A dialog's button that ends or undoes what can't be got back. The dialog
 * opens by itself, when the tower has answered: a second tap meant for the
 * button that asked for it must not press this one. Inside [SaysAbove], with
 * [NotSentAbove] at the end of the dialog's text.
 */
@Composable
fun FinalButton(text: String, onClick: () -> Unit) {
    val still = rememberStill(text)
    TextButton(onClick = still.tap(JUST_HERE) { onClick() }, modifier = Modifier.still(still)) { Text(text, color = tc.failed) }
}

/** The answer's click: [act] with how long it had stood still, or the words why the press didn't count. */
@Composable
fun Still.tap(act: (Long) -> Unit): () -> Unit = tap(null, act)

/** The same with [words] of its own for a press that didn't count. */
@Composable
fun Still.tap(words: String?, act: (Long) -> Unit): () -> Unit {
    val snack = LocalSnack.current
    val say = LocalNotSent.current ?: snack
    return {
        when (val p = press()) {
            is Press.Counts -> act(p.ms)
            is Press.Not -> say(words ?: p.why.words)
        }
    }
}

/** The words why the last press didn't count, for the [NotSentAbove] of the same [SaysAbove]; null while there is nothing to say. */
private val LocalNotSentWords = compositionLocalOf<String?> { null }

/** Around a screen, sheet or dialog that sends something itself; it has [NotSentAbove] where its buttons are. */
@Composable
fun SaysAbove(asks: Any?, content: @Composable () -> Unit) {
    var said by remember { mutableStateOf<Pair<String, Long>?>(null) }
    LaunchedEffect(said) {
        if (said == null) return@LaunchedEffect
        // Short: it lies over the last lines above the buttons.
        delay(2_500)
        said = null
    }
    CompositionLocalProvider(LocalAsks provides asks, LocalNotSent provides { said = it to SystemClock.uptimeMillis() }, LocalNotSentWords provides said?.first, content = content)
}

/** Says there that a press didn't count, right above the button that is to be tapped again. It has no height of its own, so nothing moves by it. */
@Composable
fun NotSentAbove(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().height(0.dp).zIndex(1f)) {
    LocalNotSentWords.current?.let { NotSentWords(it, Modifier.fillMaxWidth().wrapContentHeight(Alignment.Bottom, unbounded = true)) }
}

/** Why the last press didn't count. It takes no tap through to what it lies on; [onTap]: there is something to see about it. */
@Composable
fun NotSentWords(text: String, modifier: Modifier, onTap: (() -> Unit)? = null) = Box(
    modifier.clip(RoundedCornerShape(12.dp)).background(tc.screen)
        .then(if (onTap != null) Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Show it", onClick = onTap) else Modifier.pointerInput(Unit) {})
        .padding(horizontal = 12.dp, vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Assertive },
    contentAlignment = Alignment.CenterStart,
) { Text(text, style = MaterialTheme.typography.bodySmall, color = tc.screenText) }

/** In every menu and dialog over cards: a second tap meant for it doesn't answer the card that shows when it closes. */
@Composable
fun CoversCards() {
    DisposableEffect(Unit) { onDispose { Stage.cleared() } }
}
