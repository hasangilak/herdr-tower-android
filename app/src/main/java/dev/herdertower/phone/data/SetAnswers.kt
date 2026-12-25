package dev.herdertower.phone.data

import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionBack
import dev.herdertower.phone.api.FilePart
import dev.herdertower.phone.api.Question
import dev.herdertower.phone.api.QuestionTab

/** What became of the answer this phone gave to a question set. */
enum class Fate {
    /** None was sent, or it came back: what is there is only begun. */
    Begun,
    Sending,
    /** The connection broke before the tower said anything, and it is being asked. */
    Asking,
    /** It went in, or the user put the question away: nothing of theirs is left behind. */
    In,
    Refused,
    /** The connection broke, and the tower can't say either: it may be in. */
    Unknown,
}

/** What was picked and typed on the page of a question set, with the questions it was given to. */
data class SetDraft(
    val tabs: List<QuestionTab>, val picks: Map<Int, Set<Int>>, val words: Map<Int, String>,
    /** The questions whose words are the user's own, not one of the tower's answers. */
    val own: Set<Int> = words.keys,
    val files: Map<Int, List<FilePart>> = emptyMap(),
    /** Those the user has to read before what stands there answers them: another one now, or asked once more. */
    val unread: Set<Int> = emptySet(),
) {
    /** The user's own words, as they go out. */
    val said: String get() = words.filterKeys { it in own }.toSortedMap().values.map(String::trim).filter(String::isNotEmpty).joinToString("\n\n")
}

/**
 * Words of the user's for a question that is over, with no card or page left
 * to find them on. [id]: the card's or the question set's.
 */
data class Unsent(val id: String, val title: String, val words: String, val fate: Fate, val atMs: Long, val space: String? = null, val over: Boolean = false) {
    /** Which line it is: a card can have several, each with other words. */
    val line: String get() = "$id/${words.trim()}"

    /** Whether it is the line of these [words] for the card [id]. */
    fun isOf(id: String, words: String): Boolean = this.id == id && this.words.trim() == words.trim()
}

/** What a set's page says beyond the [Fate] of its answer. */
data class SetNote(
    /** Why the last answer was refused: the tower's next list says only that the question is open. */
    val why: String? = null,
    /** The tower had confirmed the answer, and the question is open all the same. */
    val reopened: Boolean = false,
)

/**
 * What this phone keeps for the question sets the user gave something to:
 * their words, and what became of the answer. A page asks here, for it can be
 * made anew (the phone was turned) while an answer is on its way. By the set's
 * id as it is now: a set that is read again goes on under a new one.
 */
class SetAnswers {
    private class Kept(var over: Boolean) {
        var draft: SetDraft? = null
        var fate = Fate.Begun
        /** The user's own words in what was sent last. */
        var sent = ""
        var title = ""
        var card: String? = null
        /** Its questions' names, as the tower puts them before their answers. */
        var names = emptyList<String>()
        /** The questions that stood on its card when the answer went, by their number; null: no card was there. */
        var asked: Set<Int>? = null
        var space: String? = null
        /** What its card said when the answer went; [waits] while it can still say something else. */
        var again: DecisionBack? = null
        var waits = false
        /** A list with the set still open says nothing until then: its answer went in a moment ago, or its words are read. */
        var until = 0L
        /** An answer went out whose reply never came. */
        var doubt = false
        /** The tower can tell what became of the answer once the set is over, and wasn't asked. */
        var ask = false
        /** What it is when the tower can't. */
        var otherwise = Fate.Unknown
        /** Its answer was taken back: the set comes again, and what was given to it with it. */
        var back = false
        /** The tower is asked to give the answer back: the list can say that it did before the reply does. */
        var goingBack = false
        /** It was asked to, and its reply was lost: it may have. */
        var maybeBack = false
        var note = SetNote()
        var atMs = 0L

        val said get() = draft?.said ?: sent
    }

    private val sets = mutableMapOf<String, Kept>()
    private val goesOn = mutableMapOf<String, String>()
    private var listed = emptySet<String>()

    /** What the screens see of it. */
    data class View(val goesOn: Map<String, String> = emptyMap(), val fates: Map<String, Fate> = emptyMap(), val notes: Map<String, SetNote> = emptyMap(), /** Words for sets that are over, oldest first. */ val left: List<Unsent> = emptyList()) {
        fun now(id: String): String = follow(goesOn, id)
        fun fate(id: String): Fate = fates[now(id)] ?: Fate.Begun
        fun note(id: String): SetNote = notes[now(id)] ?: SetNote()
    }

    fun view(): View = View(
        goesOn.toMap(), sets.mapValues { it.value.fate }, sets.mapValues { it.value.note },
        sets.filterValues { it.over && it.fate in LEFT && it.said.isNotBlank() }
            // (Changed since it was sent: that is another answer, only begun.)
            .map { (id, k) -> Unsent(id, k.title, k.said, if (k.said == k.sent) k.fate else Fate.Begun, k.atMs, k.space, over = true) }.sortedBy { it.atMs },
    )

    /** The id that [id] goes on under. */
    fun now(id: String): String = follow(goesOn, id)

    fun draft(id: String): SetDraft? = sets[now(id)]?.draft

    private fun kept(id: String, q: Question?, card: Decision?): Kept {
        val at = now(id)
        return sets.getOrPut(at) { Kept(over = at !in listed) }.apply {
            q?.title?.takeIf { it.isNotBlank() }?.let { title = it }
            q?.let { names = it.tabs.flatMap { t -> listOf(t.title, t.question) } }
            if (card != null) {
                this.card = card.id
                space = card.space
            }
        }
    }

    /** What stands on the page of [q] now; null when there is nothing of the user's on it. */
    fun keep(q: Question, draft: SetDraft?, card: Decision?) {
        if (draft != null) kept(q.id, q, card).draft = draft
        else sets[now(q.id)]?.takeIf { it.draft != null }?.let {
            it.draft = null
            if (it.fate in LEFT) it.sent = ""
        }
    }

    /** An answer to [id] goes out now, with [words] of the user's. */
    fun sending(id: String, words: String, q: Question?, card: Decision?) = kept(id, q, card).run {
        doubt = doubt && sent == words
        fate = Fate.Sending
        note = SetNote()
        sent = words
        ask = false
        // (An Undo still on its way was of the answer before this one.)
        goingBack = false
        maybeBack = false
        again = card?.again
        // (The same words again after a lost reply: a question since the first try is theirs too.)
        if (!doubt) asked = card?.askedBack?.map { it.n }?.toSet()
        waits = card != null
    }

    /** The set [id] is answered once more, on its card: an Undo still on its way was of the answer before this one. */
    fun answeredAgain(id: String) {
        val k = sets[now(id)] ?: return
        k.goingBack = false
        k.maybeBack = false
    }

    /** It is in: also an answer given on its [card], which settles what was begun on the page too. */
    fun wentIn(id: String, untilMs: Long, card: Decision? = null) {
        val k = sets[now(id)] ?: return
        if (card != null) {
            k.again = card.again
            k.waits = true
        }
        k.fate = Fate.In
        k.note = SetNote()
        k.until = untilMs
        k.doubt = false
    }

    /** It didn't go in, and [why]. [known]: the tower said so, or it never got there. [over]: because another answer was first, or one from here whose reply never came. */
    fun failed(id: String, known: Boolean, over: Boolean, atMs: Long, why: String? = null) {
        val k = sets[now(id)] ?: return
        k.doubt = k.doubt || !known
        k.fate = if (k.doubt) Fate.Unknown else Fate.Refused
        k.ask = k.doubt || over
        k.waits = k.waits && k.doubt
        k.note = SetNote(why.takeIf { known })
        k.atMs = atMs
    }

    /** What to ask the tower about, once each: a set that is over, maybe by the answer from here. */
    data class Ask(val id: String, val card: String?, val words: String, val asked: Set<Int>?, val names: List<String>, /** When the set was over. */ val atMs: Long)

    fun asks(): List<Ask> = sets.filterValues { it.over && it.ask && it.fate in LEFT && it.sent.isNotBlank() }.map { (id, k) ->
        k.ask = false
        k.otherwise = k.fate
        k.fate = Fate.Asking
        Ask(id, k.card, k.sent, k.asked, k.names, k.atMs)
    }

    /** What the tower said to [asks]: in, not in, or it doesn't know. */
    fun told(id: String, wentIn: Boolean?) {
        val k = sets[now(id)]?.takeIf { it.fate == Fate.Asking } ?: return
        k.fate = when (wentIn) {
            // (What was written over it since then isn't.)
            true -> if (k.said == k.sent) Fate.In else Fate.Begun
            false -> Fate.Refused
            null -> k.otherwise
        }
    }

    /** The user put the question [id] away, or what was left of it. */
    fun putAway(id: String) {
        sets[now(id)] = Kept(over = true).apply { fate = Fate.In }
    }

    /** Copied, or put away: the words are used up. */
    fun done(id: String) {
        if (sets[now(id)]?.let { it.over && it.fate in LEFT } == true) sets.remove(now(id))
    }

    /**
     * The card of the set [id] is open and says something new since the
     * answer went ([again]): what was sent was a question ([asked]: those new
     * on it), or didn't go in. It can be answered again, with what was given.
     * False when there is nothing new.
     */
    fun cameBack(id: String, again: DecisionBack?, asked: List<AskedBack>): Boolean {
        val k = sets[now(id)]?.takeIf { it.waits && it.fate != Fate.Sending && it.again != again } ?: return false
        k.waits = false
        k.doubt = false
        k.ask = false
        k.fate = Fate.Begun
        k.note = SetNote()
        // Words that were a question are used up. The tower puts those of several fields into one text: which of them asked, nobody knows.
        k.draft = k.draft?.let { d ->
            val one = d.words.filter { (t, w) -> t in d.own && w.isNotBlank() }.entries.singleOrNull()
            if (one != null && asked.any { same(it.words, one.value) }) d.copy(words = d.words - one.key, own = d.own - one.key) else d
        }
        return true
    }

    /** The answer to [id] is being taken back, or isn't any more: until its reply is there a set that is open again is that. */
    fun takingBack(id: String, on: Boolean) {
        val k = sets[now(id)] ?: return
        k.goingBack = on
        if (on) k.maybeBack = false
    }

    /** Whether the answer that is being taken back is still the last one to [id]: with the list first, it can have been answered again before the reply came. */
    fun goesBack(id: String): Boolean = sets[now(id)]?.goingBack == true

    fun fateOf(id: String): Fate? = sets[now(id)]?.fate

    /** The tower was asked to give the answer to [id] back, and nobody knows whether it did. */
    fun maybeTakenBack(id: String) {
        val k = sets[now(id)]?.takeIf { it.goingBack } ?: return
        k.goingBack = false
        // (Open again by now: that is known, and what was given is there.)
        k.maybeBack = k.fate == Fate.In
    }

    /** The answer to [id] was taken back before it went in: what was given is there again. */
    fun takenBack(id: String) {
        val k = sets[now(id)] ?: return
        k.goingBack = false
        k.maybeBack = false
        k.note = SetNote()
        k.fate = Fate.Begun
        k.waits = false
        k.doubt = false
        k.ask = false
        // (Not when it never left: it would count for a later time.)
        k.back = k.over
    }

    /** The sets as the tower lists them now. */
    fun listed(open: List<Question>, atMs: Long) {
        listed = open.map { it.id }.toSet()
        val old = open.mapNotNull { q -> q.replaces?.takeIf { it != q.id }?.let { it to q.id } }
        // One that is there as itself goes on as nothing else: an id is made of the words, and comes again with them.
        listed.forEach { id -> if (old.none { it.first == id }) goesOn.remove(id) }
        for ((was, now) in old) {
            goesOn.remove(now)
            goesOn[was] = now
            val k = sets.remove(was) ?: continue
            if (sets[now]?.let { !it.over && it.draft != null } != true) sets[now] = k.apply { over = false }
        }
        val asking = open.filter { it.status == "open" }.map { it.id }.toSet()
        for ((id, k) in sets) when {
            id !in listed -> if (!k.over) {
                k.over = true
                k.atMs = atMs
            }
            k.over -> askedAnew(k)
            (k.goingBack || k.maybeBack) && k.fate == Fate.In && id in asking -> {
                k.fate = Fate.Begun
                k.maybeBack = false
            }
            // Open for so long after its answer went in: it can be answered again, and nobody knows what became of that one.
            k.fate == Fate.In && id in asking && atMs >= k.until -> {
                k.fate = Fate.Unknown
                k.note = SetNote(reopened = true)
                k.ask = true
            }
        }
    }

    /** The same question once more: words left from the last time are there, and answer it only once it was read. */
    private fun askedAnew(k: Kept) {
        k.over = false
        if (k.fate == Fate.Sending) return
        if (!k.back && !k.goingBack) {
            // (Those of an answer that was maybe taken back too: else they would be gone.)
            k.draft = k.draft?.takeIf { (k.fate != Fate.In || k.maybeBack) && it.said.isNotBlank() }
                ?.let { d -> d.words.filter { (t, w) -> t in d.own && w.isNotBlank() }.let { d.copy(picks = emptyMap(), words = it, own = it.keys, unread = it.keys) } }
            k.sent = ""
        }
        k.back = false
        k.maybeBack = false
        k.waits = false
        k.doubt = false
        k.ask = false
        k.note = SetNote()
        k.fate = Fate.Begun
    }

    /** Another tower: nothing here is about its questions. */
    fun clear() {
        sets.clear()
        goesOn.clear()
        listed = emptySet()
    }

    companion object {
        /** The words stay with the user after these. */
        private val LEFT = setOf(Fate.Begun, Fate.Refused, Fate.Unknown)

        private fun follow(goesOn: Map<String, String>, id: String): String {
            // (It has an end: what a set goes on as goes on as nothing itself when that is noted.)
            var at = id
            while (true) at = goesOn[at] ?: return at
        }

        internal fun same(a: String, b: String): Boolean = a.split(SPACES).filter(String::isNotEmpty) == b.split(SPACES).filter(String::isNotEmpty)
        private val SPACES = Regex("\\s+")
    }
}
