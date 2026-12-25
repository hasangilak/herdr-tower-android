package dev.herdertower.phone.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.herdertower.phone.api.Question
import dev.herdertower.phone.api.QuestionTab
import dev.herdertower.phone.api.QuestionsApi
import dev.herdertower.phone.data.Fate
import dev.herdertower.phone.data.SetDraft
import dev.herdertower.phone.data.SetNote

/**
 * The page of a question set for as long as it is open. The tower can read the
 * set's dialog again: it is another set then, which says whose place it takes,
 * and the page goes on as that one. What was given to questions that are the
 * same stays. Where one is another now the user's words stay in its field, but
 * they answer it only once it was read ([unread]). When the set is over without
 * the user's answer, their words are there to copy. What became of an answer
 * from here the page is told ([fate]): it can be made anew while one is on its way.
 */
class SetPage(id: String, kept: SetDraft? = null) {
    /** The set the page shows now. */
    var id by mutableStateOf(id); private set
    /** Its last copy: once it is over, what it asked. */
    var shown by mutableStateOf<Question?>(null); private set
    private var open by mutableStateOf(false)
    var drafts by mutableStateOf(emptyMap<Int, TabDraft>()); private set
    /** The questions that are others than what was picked or typed there was given to. */
    var changed by mutableStateOf(emptySet<Int>()); private set
    /** Those of them the user hasn't read yet: what stands there doesn't count. */
    var unread by mutableStateOf(emptySet<Int>()); private set
    /** Those of [changed] that are the same as before, asked once more. */
    var again by mutableStateOf(emptySet<Int>()); private set
    /** What became of the last answer to it from here. */
    var fate by mutableStateOf(Fate.Begun); private set
    var note by mutableStateOf(SetNote()); private set
    /** It went in: the page is done, whatever the set does then. */
    var sent by mutableStateOf(false); private set
    /** Nobody knows yet whether it is in. */
    val busy: Boolean get() = fate == Fate.Sending || fate == Fate.Asking

    private var waiting: SetDraft? = kept
    /** For each [unread] one the question its words were given to: a page made anew (the phone was turned) has to know it too. */
    private var given = emptyMap<Int, QuestionTab>()

    enum class End {
        Open,
        /** Answered, here or elsewhere, and no words of the user's are left behind. */
        Done,
        /** Over without the words the user typed. */
        Lost,
    }

    /** The open sets as they are now, what became of the answer from here, and the id the page's set goes on under. The set it shows then. */
    fun look(all: List<Question>, fate: Fate = Fate.Begun, now: String = id, note: SetNote = SetNote()): Question? {
        this.fate = fate
        this.note = note
        if (fate == Fate.In) sent = true
        val set = QuestionsApi.standsFor(all, now)
        val wasOpen = open
        open = set != null
        if (set != null) show(set, wasOpen)
        return shown
    }

    private fun show(now: Question, wasOpen: Boolean) {
        val before = shown
        val from = before?.tabs ?: waiting?.tabs
        // Over, and there once more under the same id: asked anew.
        var anew = if (before != null && !wasOpen && now.id == id) drafts.keys else emptySet()
        if (before == null) waiting?.let { w ->
            drafts = w.tabs.indices.filter { it in w.picks || it in w.words || it in w.files || it in w.unread }
                .associateWith { TabDraft(w.picks[it].orEmpty(), w.words[it].orEmpty(), w.files[it].orEmpty(), touched = true) }
            anew = w.unread
        }
        waiting = null
        if (from != null && (from != now.tabs || anew.isNotEmpty())) carry(from, now, anew)
        shown = now
        id = now.id
    }

    /** [anew]: those that have to be read also when they are the same. */
    private fun carry(from: List<QuestionTab>, now: Question, anew: Set<Int>) {
        val next = mutableMapOf<Int, TabDraft>()
        val others = mutableSetOf<Int>()
        for ((t, d) in drafts) {
            val tab = now.tabs.getOrNull(t) ?: continue
            if (t !in anew && from.getOrNull(t)?.let { QuestionsApi.sameTab(it, tab) } == true) next[t] = d
            else if (d.touched || t in unread) {
                // An option's place means another one there: only their own words stay, with the files for them.
                others += t
                if (t !in unread) given = given + (t to (from.getOrNull(t) ?: QuestionTab()))
                next[t] = TabDraft(other = d.other, files = d.files, touched = d.other.isNotBlank() || d.files.isNotEmpty())
            }
        }
        drafts = next
        changed = changed.filter { it in next }.toSet() + others
        unread = unread.filter { it in next }.toSet() + others
        again = (again - others).filter { it in next }.toSet() + others.filter { t -> given[t]?.let { QuestionsApi.sameTab(it, now.tabs[t]) } == true }
    }

    /** The user looks at question [t], to its end, since a moment. */
    fun read(t: Int) {
        unread = unread - t
        given = given - t
    }

    fun set(t: Int, d: TabDraft) {
        val q = shown ?: return
        if (t in q.tabs.indices) drafts = QuestionModel.withDefaults(q, drafts) + (t to d)
    }

    /** Words said for the question [asked], which may be another one by now. */
    fun heard(t: Int, asked: QuestionTab?, d: TabDraft, words: String) {
        val tab = shown?.tabs?.getOrNull(t) ?: return
        if (asked != null && (asked == tab || QuestionsApi.sameTab(asked, tab))) return set(t, d)
        set(t, TabDraft(other = words, files = drafts[t]?.files.orEmpty(), touched = true))
        changed = changed + t
        if (t !in unread) given = given + (t to (asked ?: QuestionTab()))
        unread = unread + t
    }

    fun end(): End = when {
        // (Its words can be a question to the tower: the set is open again then, at once even, and its card says so.)
        sent -> End.Done
        // (Until its result is there nobody knows whether the words went in.)
        open && shown?.status != "answered" || busy -> End.Open
        words().isNotEmpty() -> End.Lost
        else -> End.Done
    }

    /** The user's own words, each with its question. */
    fun words(): List<Pair<String, String>> = shown?.let { q -> q.tabs.indices.mapNotNull { t -> own(q, t)?.let { q.tabs[t].question.ifBlank { q.title } to it } } }.orEmpty()

    /** (One of the tower's answers that was only tapped isn't the user's words.) */
    private fun own(q: Question, t: Int): String? =
        drafts[t]?.takeIf { d -> d.touched && q.recommendationsFor(t).none { QuestionModel.matches(q.tabs[t], d, it) } }?.other?.trim()?.takeIf { it.isNotEmpty() }

    /** To find it all again when the page is opened once more; null when there is nothing of the user's on it. */
    fun keep(): SetDraft? {
        val q = shown ?: return null
        // (One that changed under a pick has nothing left on it, and is still to be read.)
        val all = drafts.filter { (t, d) -> t in unread || d.touched && (d.picks.isNotEmpty() || d.other.isNotBlank() || d.files.isNotEmpty()) }.ifEmpty { return null }
        return SetDraft(
            q.tabs.mapIndexed { t, tab -> if (t in unread) given[t] ?: tab else tab }, all.mapValues { it.value.picks }, all.mapValues { it.value.other },
            all.keys.filter { own(q, it) != null }.toSet(), all.mapValues { it.value.files }, unread,
        )
    }
}
