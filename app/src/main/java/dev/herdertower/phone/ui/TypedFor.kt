package dev.herdertower.phone.ui

import dev.herdertower.phone.api.Decision

/**
 * What the user's own words answer, while they are being typed. The question
 * can change under them, or leave the queue: the words stay, and they go out
 * only with a press that comes after what they answer now was in view.
 * Without a clock or a screen of its own. [listed]: the card opened was in the
 * queue once; when it isn't there now, it has left it.
 */
class TypedFor(opened: Decision, atMs: Long, private var listed: Boolean = false) {
    /** What became of the question the field opened with. */
    enum class Turn {
        Same,
        /** Another question stands there. */
        Another,
        /** The same one, asked once more after it was over. */
        Again,
        /** The same question over another text or command, or with a risk that turned out high: only the card shows that. */
        Text,
    }

    /** [shown]: the question as it is by now; [since]: when it came into view. */
    data class Ask(val shown: Decision, val since: Long, val turn: Turn = Turn.Same, val gone: Boolean = false) {
        val changed: Boolean get() = turn != Turn.Same

        /** The whole question, also where the card's headline is a cut one: nobody has read this one yet. */
        val question: String get() = if (changed && shown.title.endsWith("…")) shown.titleFull?.takeIf { it.isNotBlank() } ?: shown.title else shown.title

        /** Words can go out to it from here at all. */
        val sends: Boolean get() = !gone && turn != Turn.Text

        /** [readMs]: since when a changed question had been in view as a whole, null while it hadn't. The one the field opened with was read on its card. */
        fun counts(atMs: Long, readMs: Long?): Boolean = atMs - since >= STILL_MS && (!changed || !sends || readMs != null && atMs - readMs >= STILL_MS)
    }

    private var ask = Ask(opened, atMs)

    /** [now]: the card in the queue, or null when it isn't there. */
    fun look(now: Decision?, atMs: Long): Ask {
        // (One that never was in the queue, a card on hold or a muted space's, hasn't left it either.)
        if (now != null) listed = true
        val gone = now == null && listed
        ask = when {
            gone != ask.gone && now == null -> ask.copy(since = atMs, gone = true)
            now != null && !asksSame(ask.shown, now) -> Ask(now, atMs, turn(ask.shown, now))
            gone != ask.gone -> ask.copy(since = atMs, gone = false)
            else -> ask
        }
        return ask
    }

    companion object {
        fun asksSame(shown: Decision, now: Decision): Boolean =
            !SteadyModel.asksAnew(shown, now) && SteadyModel.news(shown, now) != SteadyModel.News.Changed

        private fun turn(shown: Decision, now: Decision): Turn = when {
            asked(shown) != asked(now) -> Turn.Another
            SteadyModel.asksAnew(shown, now) -> Turn.Again
            else -> Turn.Text
        }

        /** The question as it was asked, whatever headline the tower gave it. */
        private fun asked(d: Decision): String = listOf(d.asked, d.titleFull, d.title).firstOrNull { !it.isNullOrBlank() }.orEmpty().trim()

        /** What stands above the question then. [refused]: a press came too soon after it. Short: with large letters the question has to fit under it. */
        fun notice(ask: Ask, refused: Boolean, copied: Boolean = false): String = when {
            ask.gone -> gone(refused, copied)
            ask.turn == Turn.Text -> if (refused) "Nothing sent: this has changed. Look at the card." else "This has changed. Look at the card."
            ask.turn == Turn.Again -> if (refused) "Nothing sent: it is asked again." else "It is asked again:"
            else -> if (refused) CHANGED_REFUSED else CHANGED
        }

        fun gone(refused: Boolean, copied: Boolean): String =
            if (copied) "Copied. This has left your queue." else if (refused) "Nothing sent: this has left your queue." else "This has left your queue. You can copy your words."

        const val CHANGED = "The question has changed:"
        const val CHANGED_REFUSED = "Nothing sent: the question has changed."
    }
}
