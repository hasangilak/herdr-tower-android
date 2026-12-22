package dev.herdertower.phone.ui

import android.os.SystemClock
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Whether a text that scrolls was on the screen as a whole: from its start on,
 * each part at rest for a moment. Its end alone says nothing: a field with the
 * cursor under it pulls the view there past everything above.
 */
class ReadThrough {
    /** What stands in the view now, in pixels of the text. */
    data class View(val top: Int, val bottom: Int, val height: Int, val since: Long)

    var view by mutableStateOf<View?>(null)
    /** Read down to here. */
    private var to by mutableIntStateOf(0)
    /** Since when all of it was in view; null while something wasn't yet. */
    var doneAt by mutableStateOf<Long?>(null); private set

    internal val place = BringIntoViewRequester()

    /** [v] stood still for a moment. */
    fun rested(v: View) {
        if (v.top > to + SLACK) return
        to = maxOf(to, v.bottom)
        if (doneAt == null && to >= v.height - SLACK) doneAt = v.since
    }

    /** What wasn't in view yet begins above what is. */
    val above: Boolean get() = view?.let { it.top > to + SLACK } == true

    /** Where the next part begins, with a little of the last one, for a view of [height]. */
    fun next(height: Int): Int = (to - height / 5).coerceAtLeast(0)

    /** Scrolls the next part into view. */
    suspend fun more(scroll: ScrollState) {
        val from = next(scroll.viewportSize).toFloat()
        place.bringIntoView(Rect(0f, from, 1f, from + scroll.viewportSize))
    }

    private companion object {
        /** Pixels lost to rounding. */
        const val SLACK = 2
    }
}

/** So long a part stands still before it counts as shown. */
private const val REST_MS = 200L

/** On the text itself. */
fun Modifier.readThrough(read: ReadThrough): Modifier = composed {
    val view = read.view
    LaunchedEffect(read, view) {
        delay(REST_MS)
        if (view != null) read.rested(view)
    }
    bringIntoViewRequester(read.place).onGloballyPositioned { at ->
        val seen = at.boundsInWindow()
        val top = at.positionInWindow().y
        val v = if (seen.height <= 0f) null else ReadThrough.View((seen.top - top).roundToInt(), (seen.bottom - top).roundToInt(), at.size.height, SystemClock.uptimeMillis())
        if (v?.copy(since = 0) != read.view?.copy(since = 0)) read.view = v
    }
}

/** On the button that stands in the place of Send until then: it shows the next part and sends nothing. */
fun showRest(read: ReadThrough, large: Boolean): String = (if (large) "More " else "Show the rest ") + if (read.above) "↑" else "↓"
