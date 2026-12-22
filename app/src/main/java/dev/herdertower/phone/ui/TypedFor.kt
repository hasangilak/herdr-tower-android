package dev.herdertower.phone.ui

import dev.herdertower.phone.api.Decision

/**
 * What the user's own words answer, while they are being typed. The question
 * can change under them, or leave the queue: the words stay, and they go out
 * only with a press that comes after what they answer now was in view.
 * Without a clock or a screen of its own.
 */
class TypedFor(opened: Decision, atMs: Long) {
    /** [shown]: the question as it is by now; [since]: when it came into view; [changed]: another one than the field opened with. */
    data class Ask(val shown: Decision, val since: Long, val changed: Boolean = false, val gone: Boolean = false) {
        fun counts(atMs: Long): Boolean = atMs - since >= STILL_MS
    }

    private var ask = Ask(opened, atMs)
    /** One that never was in the queue (a card on hold, a muted space's) hasn't left it either. */
    private var listed = false

    /** [now]: the card in the queue, or null when it isn't there. */
    fun look(now: Decision?, atMs: Long): Ask {
        if (now != null) listed = true
        val gone = now == null && listed
        ask = when {
            gone != ask.gone && now == null -> ask.copy(since = atMs, gone = true)
            now != null && !asksSame(ask.shown, now) -> Ask(now, atMs, changed = true)
            gone != ask.gone -> ask.copy(since = atMs, gone = false)
            else -> ask
        }
        return ask
    }

    companion object {
        fun asksSame(shown: Decision, now: Decision): Boolean =
            !SteadyModel.asksAnew(shown, now) && SteadyModel.news(shown, now) != SteadyModel.News.Changed

        /** What stands above the question then. [refused]: a press came too soon after it. Short: with large letters the question has to fit under it. */
        fun notice(ask: Ask, refused: Boolean, copied: Boolean = false): String = when {
            ask.gone && copied -> "Copied. This has left your queue."
            ask.gone -> if (refused) "Nothing sent: this has left your queue." else "This has left your queue. You can copy your words."
            else -> if (refused) "Nothing sent: the question has changed." else "The question has changed:"
        }
    }
}
