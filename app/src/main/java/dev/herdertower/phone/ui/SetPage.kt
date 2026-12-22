package dev.herdertower.phone.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.herdertower.phone.api.Question
import dev.herdertower.phone.api.QuestionTab
import dev.herdertower.phone.api.QuestionsApi
import dev.herdertower.phone.data.TowerSession.SetDraft

/**
 * The page of a question set for as long as it is open. The tower can read the
 * set's dialog again: it is another set then, which says whose place it takes,
 * and the page goes on as that one. What was given to questions that are the
 * same stays. Where one is another now the user's words stay in its field, but
 * they answer it only once it was read ([unread]). When the set is over without
 * the user's answer, their words are there to copy.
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
    /** An answer from this page is on its way, or went in. */
    var sending by mutableStateOf(false)
    var mine by mutableStateOf(false)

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

    /** The open sets as they are now. */
    fun look(all: List<Question>) {
        val now = QuestionsApi.standsFor(all, id)
        open = now != null
        if (now == null) return
        val before = shown
        val from = before?.tabs ?: waiting?.tabs
        if (before == null) waiting?.let { w ->
            drafts = w.tabs.indices.filter { it in w.picks || it in w.words }.associateWith { TabDraft(w.picks[it].orEmpty(), w.words[it].orEmpty(), touched = true) }
        }
        waiting = null
        if (from != null && from != now.tabs) carry(from, now)
        shown = now
        id = now.id
    }

    private fun carry(from: List<QuestionTab>, now: Question) {
        val next = mutableMapOf<Int, TabDraft>()
        val others = mutableSetOf<Int>()
        for ((t, d) in drafts) {
            val tab = now.tabs.getOrNull(t) ?: continue
            if (from.getOrNull(t)?.let { QuestionsApi.sameTab(it, tab) } == true) next[t] = d
            else if (d.touched) {
                // An option's place means another one there: only their own words stay, with the files for them.
                others += t
                if (t !in unread) given = given + (t to (from.getOrNull(t) ?: QuestionTab()))
                next[t] = TabDraft(other = d.other, files = d.files, touched = d.other.isNotBlank() || d.files.isNotEmpty())
            }
        }
        drafts = next
        changed = changed.filter { it in next }.toSet() + others
        unread = unread.filter { it in next }.toSet() + others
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
        mine && !sending -> End.Done
        // (Until its result is there nobody knows whether the words went in.)
        open && shown?.status != "answered" || sending -> End.Open
        words().isNotEmpty() -> End.Lost
        else -> End.Done
    }

    /** The user's own words, each with its question. */
    fun words(): List<Pair<String, String>> = shown?.let { q ->
        // (One of the tower's answers that was only tapped isn't the user's words.)
        q.tabs.indices.mapNotNull { t -> drafts[t]?.takeIf { d -> d.touched && q.recommendationsFor(t).none { QuestionModel.matches(q.tabs[t], d, it) } }?.other?.trim()?.takeIf { it.isNotEmpty() }?.let { q.tabs[t].question.ifBlank { q.title } to it } }
    }.orEmpty()

    /** To find it all again when the page is opened once more; null when there is nothing of the user's on it. */
    fun keep(): SetDraft? {
        val q = shown ?: return null
        val own = drafts.filter { (_, d) -> d.touched && (d.picks.isNotEmpty() || d.other.isNotBlank()) }.ifEmpty { return null }
        return SetDraft(q.tabs.mapIndexed { t, tab -> if (t in unread) given[t] ?: tab else tab }, own.mapValues { it.value.picks }, own.mapValues { it.value.other })
    }
}
