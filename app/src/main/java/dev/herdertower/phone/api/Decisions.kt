package dev.herdertower.phone.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A session a decision is about; [waiting]: blocked on it now (false: it works on something else meanwhile). */
@Serializable
data class DecisionSession(
    val address: String = "",
    val name: String = "",
    val waiting: Boolean = true,
    /** A question's or permission's session: its own question set. */
    @SerialName("question_id") val questionId: String? = null,
) {
    val label: String get() = name.ifBlank { address }
}

/** One answer a decision offers; [pick] is the tower's own. [was]: what it was called before the tower gave it other words (null: nothing else). */
@Serializable
data class DecisionOption(val label: String = "", val why: String = "", val pick: Boolean = false, val was: String? = null)

/**
 * What a button of a card sends where that isn't what it says: [text] to the
 * letter (plain, with its line breaks, often long), and in [note] what the
 * button does besides, in the tower's words ("": nothing). [choice] is the
 * option's place on the card, [tab] its question's where a card has several;
 * a PR's own button has neither, its [question] is the PR's key.
 */
@Serializable
data class DecisionSends(val question: String = "", val tab: Int? = null, val choice: Int? = null, val label: String = "", val text: String = "", val note: String = "")

/**
 * A pull request a merge decision lists, in the order to merge them:
 * [checks] is `pass`, `pending`, `fail` or `none`, [note] the checks in
 * words, [merge] what its chip's Merge button would do.
 */
@Serializable
data class DecisionPr(
    val repo: String = "",
    val number: Long = 0,
    val base: String = "",
    val checks: String = "",
    @SerialName("key") val prKey: String = "",
    val title: String = "",
    @SerialName("url") val link: String = "",
    val note: String = "",
    val session: String? = null,
    val merge: PrGate? = null,
    /** Whether it needs a human code review (a tower with `scores`). */
    val score: PrScore? = null,
    /** Its plan's checks as they stand (a tower with `validation`). */
    val validation: PrValidation? = null,
    /** Who outside depends on what it changes (a tower with `impact`). */
    val impact: PrImpact? = null,
    /** Its description on GitHub ("": it has none); null: the tower hasn't looked (or doesn't say). */
    val body: String? = null,
    /** Its description in one or two plain sentences, what it changes for users and any risk ("": not made yet). */
    val summary: String = "",
    /** It had no description and the tower asked its session to write one. */
    @SerialName("asked_body") val askedBody: Boolean = false,
) {
    val ref: PrRef? get() = PrRef.of(repo, number)
    val key: String get() = prKey.ifBlank { "$repo#$number" }
    val url: String? get() = link.ifBlank { null } ?: ref?.let { "https://github.com/${it.owner}/${it.repo}/pull/${it.number}" }
}

/**
 * The one thing the tower puts in front of the user: a decision only they
 * can make (herder-tower docs/mobile-api.md, "The Quiet Tower"). [kind] is
 * `permission`, `question`, `merge`, `choice`, `failed` or `raised`; [why]
 * the reason or category; [state] `open`, `answering`, `answered`,
 * `stopped` or `dismissed`; [muted]: its space is muted (in the space's own
 * queue only, never notified).
 */
@Serializable
data class Decision(
    val id: String = "",
    val key: String = "",
    val kind: String = "",
    val space: String = "",
    val sessions: List<DecisionSession> = emptyList(),
    /** How many sessions are blocked on it now; 0: nothing is blocked. */
    val waiting: Int = 0,
    /** The decision itself, short (at most about 110 characters): shown whole, never cut here. A long one's rest leads [detail]. */
    val title: String = "",
    /** The whole title, as asked (a tower from 24c1c47 on; null before). */
    @SerialName("title_full") val titleFull: String? = null,
    /** What was asked first, word for word, when [title] says it in other words or only its beginning ("": it says just that; null: a tower that doesn't tell). [summary] starts with it. */
    val asked: String? = null,
    val why: String = "",
    val options: List<DecisionOption> = emptyList(),
    /** The tower's pick: an option's label. */
    val pick: String? = null,
    val prs: List<DecisionPr> = emptyList(),
    /** What its buttons send beyond their words; empty: each says all it sends; null: a tower that doesn't tell. */
    val sends: List<DecisionSends>? = null,
    /** The question set behind it (`/v1/questions/{id}`): its first session's. */
    @SerialName("question_id") val questionId: String? = null,
    /** A failed decision's agenda task. */
    val task: String? = null,
    @SerialName("first_ms") val firstMs: Long = 0,
    @SerialName("last_ms") val lastMs: Long = 0,
    val count: Int = 1,
    val state: String = "open",
    val muted: Boolean = false,
    /** What it is about in full (a command, a plan), when the title alone doesn't say (from a question set). */
    val detail: String = "",
    /** What it is about in a sentence or two, plain words: shown whole ("": a command or a plan, or an older tower). */
    val summary: String = "",
    /** All there is to read, in markdown, when the card shows less of it ("": it shows all of it). */
    val full: String = "",
    /** A question's risk and confidence, and what they decided (a tower with `scoring`). */
    val scores: Scores? = null,
    /**
     * What an answer does that can't be taken back: `merge`, `deploy`,
     * `delete`, `spend`, `secrets`, or a word this app doesn't know. Only what
     * is certain, so an empty list promises nothing; null: a tower from before it.
     */
    val does: List<String>? = null,
    /** On hold: the user took it off their plate until it changes (it is listed apart, never counted or notified). */
    val hold: DecisionHold? = null,
    /** Back from hold: why it came back (it stays on the card until it is answered or held again). */
    val back: DecisionBack? = null,
    /** The same card asked again minutes after it closed (the same id): why ("Asked again: you answered …") and when. */
    val again: DecisionBack? = null,
    /** What the user asked back on it before they decide, oldest first, each with its answer once it has one. */
    @SerialName("asked_back") val askedBack: List<AskedBack> = emptyList(),
    /** A merge card's: what the user asked to have added to its PRs, as sent to their sessions, oldest first (the card stays open). */
    val notes: List<PrNote> = emptyList(),
    /** Who answered or closed it: `mac`, `phone:<device>`, a tower's name, "" when nobody's answer did. */
    val by: String = "",
    /** What it was answered. */
    val answer: String = "",
    /** Why the last answer from this phone didn't go in (never from the tower). */
    @Transient val error: String? = null,
) {
    /**
     * Why it is back from hold, if it is. A card whose answer never reached its
     * session has [back] too, the same as its [again], only to be notified once.
     */
    val fromHold: DecisionBack? get() = back?.takeIf { it != again }

    /** On hold: under On hold only, never counted. */
    val held: Boolean get() = hold != null

    /**
     * Held by the tower itself (a merge raise waiting for its PR's merge
     * card): it comes back by itself, not by the user. Only towers from
     * 24c1c47 to before ecc2264 list these under on_hold; from ecc2264 on the
     * merge card is the only card the user sees, so none come.
     */
    val heldByTower: Boolean get() = hold?.by == "tower"

    /** It can be answered now. */
    val open: Boolean get() = state == "open"

    /** This phone is sending its answer right now (the phone's own mark, never the tower's): the card stays where it is until the tower has it. */
    val sending: Boolean get() = state == DecisionsApi.SENDING

    /** The user's still: what "3 need you" counts, one whose answer the tower doesn't have yet included. */
    val yours: Boolean get() = open || sending

    /** It is still in the queue: open, or its answer going in. */
    val live: Boolean get() = state == "open" || state == "answering" || sending

    /**
     * [again] says what became of a question of the user's on it: it asks what it asked before. The line has that question's time; one about
     * a question that nobody got can have a time of its own, and then the reason in its words tells.
     */
    val againIsTheirQuestion: Boolean get() = again?.let { line ->
        askedBack.any { line.atMs != null && (it.atMs == line.atMs || it.answeredMs == line.atMs) || it.nobody && it.reason.isNotEmpty() && it.reason in line.why }
    } == true

    /**
     * A question of the user's on it that nobody got: the tower stopped trying to hand it on. No answer comes by itself.
     * The question says so itself; from a tower before that, only the time of [again] does, which is none of the question's own.
     */
    val unheard: Boolean get() = askedBack.any { it.nobody } || again?.atMs != null && !againIsTheirQuestion && askedBack.any { !it.answered }

    /** The same for the question asked in [words]: of several on the card only that one, where the tower says which. */
    fun unheard(words: String): Boolean =
        if (askedBack.any { it.nobody }) askedBack.lastOrNull { it.words.trim() == words.trim() }?.nobody ?: true else unheard

    /** The answer to a question of the user's, when that is the last thing that happened to it. */
    val news: AskedBack? get() = again?.atMs?.let { at -> askedBack.filter { it.answered && it.answeredMs == at }.maxByOrNull { it.n } }

    /** Made here from a question or from waiting PRs, for a tower without the Quiet Tower. */
    val legacy: Boolean get() = id.startsWith(DecisionsApi.LEGACY)
}

/**
 * A decision on hold: the user's words ([reason], "" when none), who held it
 * (`mac`, `phone:<device>`, `tower`, `tower-<space>`, `cli`), since when,
 * and the PRs its reason names (one merging brings it back).
 */
@Serializable
data class DecisionHold(
    val reason: String = "",
    val by: String = "",
    @SerialName("since_ms") val sinceMs: Long = 0,
    @SerialName("until_prs") val untilPrs: List<String> = emptyList(),
)

/**
 * A question the user typed on a card ("is it tested?"): it settles nothing,
 * the tower answers it. [n]: its number on the card, from 1; [answer] "" while
 * it waits; [by] who answered (`the tower`, or a session's name);
 * [unreached] why no tower could be reached with it, only while that is so
 * ("" also from a tower that doesn't say it here).
 */
@Serializable
data class AskedBack(
    val n: Int = 0,
    val words: String = "",
    @SerialName("at_ms") val atMs: Long = 0,
    val answer: String = "",
    val by: String = "",
    @SerialName("answered_ms") val answeredMs: Long? = null,
    val unreached: String = "",
) {
    val answered: Boolean get() = answer.isNotBlank()

    /** Nobody has it, so no answer comes by itself. */
    val nobody: Boolean get() = !answered && unreached.isNotBlank()

    /** [unreached] as it stands within a line of the tower's. */
    internal val reason: String get() = unreached.trim().trimEnd('.')
}

/**
 * An answer that waits for its session's turn to end, which can take an hour:
 * until then it can be taken back. [question]: the set it answers;
 * [decision]: the card it was given on (null: none); [own]: the tower's own.
 */
@Serializable
data class WaitingAnswer(
    val question: String = "",
    val decision: String? = null,
    val session: String = "",
    val name: String = "",
    val space: String? = null,
    val title: String = "",
    val answer: String = "",
    val own: Boolean = false,
    @SerialName("at_ms") val atMs: Long = 0,
) {
    /** What Undo takes back: its card, else its question. */
    val target: String get() = decision ?: question
}

/** `POST …/take-back`: the sessions it never went to, and those that had it already. */
@Serializable
data class TakenBack(
    val state: String = "open",
    @SerialName("taken_back") val takenBack: List<String> = emptyList(),
    @SerialName("went_in") val wentIn: List<String> = emptyList(),
    val decision: Decision? = null,
)

/** Why a decision came back from hold, and when. */
@Serializable
data class DecisionBack(val why: String = "", @SerialName("at_ms") val atMs: Long = 0)

/**
 * More the user asked for on a merge card's PRs: their words, the PRs it was
 * about (`owner/repo#n`), the sessions it went to, who sent it (`mac`,
 * `phone:<id>`, …) and when.
 */
@Serializable
data class PrNote(
    val text: String = "",
    val prs: List<String> = emptyList(),
    val to: List<String> = emptyList(),
    val by: String = "",
    @SerialName("at_ms") val atMs: Long = 0,
)

/** `POST /v1/decisions/{id}/hold` and `/unhold`: the decision as it is now. */
@Serializable
data class DecisionResponse(val decision: Decision = Decision())

/**
 * `GET /v1/decisions` and the `decisions` event: the open ones in queue
 * order; [count] is the badge (outside muted spaces, none on hold); [onHold]
 * those the user put on hold, newest hold first, in neither.
 */
@Serializable
data class DecisionsResponse(
    val space: String? = null,
    val count: Int? = null,
    val decisions: List<Decision> = emptyList(),
    @SerialName("on_hold") val onHold: List<Decision> = emptyList(),
    val closed: List<Decision> = emptyList(),
    /** What closed in the last minute, newest first: only its id, state, by and answer. Null: a tower that doesn't say. */
    val over: List<Decision>? = null,
)

/** One session's answer as it went to it: [sent] false when it was busy and gets it when it stops. */
@Serializable
data class DecisionSent(val session: String = "", val name: String = "", val sent: Boolean = true)

/**
 * What an answer did: [state] `answered`, or `answering` while a question's
 * answer is typed in. A `failed` decision says whether it was [requeued] or
 * [abandoned].
 */
@Serializable
data class DecisionAnswered(
    val ok: Boolean = true,
    val id: String = "",
    val state: String = "answered",
    val answer: String? = null,
    val sent: List<DecisionSent> = emptyList(),
    val errors: List<kotlinx.serialization.json.JsonElement> = emptyList(),
    val requeued: kotlinx.serialization.json.JsonElement? = null,
    val abandoned: kotlinx.serialization.json.JsonElement? = null,
    /** Whether the answer can become a standing rule, and the words that would ask for it. */
    val rule: DecisionRule? = null,
    /** Typed words that may ask something back are read first: whether they settle the card isn't known yet. */
    val reading: Boolean = false,
    /** Words on a merge card: what went ([note]), about which PRs, to which sessions; [state] stays `open`. */
    val note: String? = null,
    val prs: List<String> = emptyList(),
    val to: List<String> = emptyList(),
)

object DecisionsApi {
    /** [Decision.state] while this phone's answer is on its way to the tower. */
    const val SENDING = "sending"

    /** The start of an id made here (never one of the tower's). */
    const val LEGACY = "legacy-"
    const val LEGACY_QUESTION = "legacy-q:"
    const val LEGACY_MERGE = "legacy-m:"

    /**
     * The order a card's answers show in (on the card and as a notification's
     * actions), as indexes into its options: the tower's pick first, the rest
     * as given. A merge keeps its order (one answer per PR, in merge order).
     */
    fun answerOrder(d: Decision): List<Int> {
        val all = d.options.indices.toList()
        if (d.kind == "merge") return all
        val pick = all.firstOrNull { d.options[it].pick } ?: return all
        return listOf(pick) + all.filter { it != pick }
    }

    /** What [d]'s [i]th answer sends beyond its words: nothing, one entry, or with several questions one for each that has more. */
    fun sendsOf(d: Decision, i: Int): List<DecisionSends> =
        if (i !in d.options.indices) emptyList() else d.sends.orEmpty().filter { it.choice == i }.sortedBy { it.tab ?: 0 }

    /** What the button of the PR [key] on a merge card sends, if the card says so. */
    fun sendsOf(d: Decision, key: String): DecisionSends? = d.sends.orEmpty().firstOrNull { it.choice == null && it.question == key && key.isNotEmpty() }

    /** Its texts alone, as an answer gives them back and as two states of a card are compared (the tower's note is no part of what is sent). */
    fun sentWith(d: Decision, i: Int): List<String> = sendsOf(d, i).map { it.text }.filter { it.isNotEmpty() }

    /**
     * What a card said beside the words of an answer: [sends] ([sentWith]; null: its tower doesn't tell), and the question set it stands
     * for. That is the one of now: read again by the tower it has another number, and still asks and sends what the user read.
     */
    data class Said(val sends: List<String>?, val question: String?)

    fun said(d: Decision, i: Int): Said = Said(if (d.sends == null) null else sentWith(d, i), d.questionId)

    /**
     * `{"choice": 1, "label": "Not yet"}`: with the words that were read, so the tower refuses it when another answer has its place by now,
     * when it would send another text ([Said.sends]), or when it was read on another question of that session ([Said.question]).
     */
    fun choiceBody(index: Int, label: String = "", shownMs: Long? = null, said: Said? = null): String = buildJsonObject {
        put("choice", index)
        if (label.isNotBlank()) put("label", label)
        said?.sends?.let { all ->
            if (all.size > 1) put("sends", buildJsonArray { all.forEach { add(JsonPrimitive(it)) } }) else put("sends", all.firstOrNull().orEmpty())
        }
        said?.question?.let { put("shown", it) }
        shownMs?.let { put("shown_ms", it) }
    }.toString()

    /** `{"other": "…"}`. */
    fun otherBody(text: String, shownMs: Long? = null, shown: String? = null): String = buildJsonObject {
        put("other", text)
        shown?.let { put("shown", it) }
        shownMs?.let { put("shown_ms", it) }
    }.toString()

    /**
     * Words on a merge card, for its PRs: `{"other": "…"}`, or with [pr]
     * (`owner/repo#n`) `{"other": "…", "pr": "…"}` for one PR of several.
     * Without it the tower sends them to the PRs they name (`#n`), else all.
     */
    fun prNoteBody(text: String, pr: String? = null): String = buildJsonObject {
        put("other", text)
        pr?.takeIf { it.isNotBlank() }?.let { put("pr", it) }
    }.toString()

    /**
     * The `decisions` event: `{"count", "decisions":[…]}` (every open one,
     * muted ones marked), or a bare array. Null when it only says that
     * something changed: the list is read again.
     */
    fun event(data: String): DecisionsResponse? = runCatching {
        when (val e = TowerJson.parseToJsonElement(data)) {
            is JsonArray -> DecisionsResponse(decisions = TowerJson.decodeFromJsonElement(ListSerializer(Decision.serializer()), e))
            is JsonObject -> if (e["decisions"] is JsonArray) TowerJson.decodeFromJsonElement(DecisionsResponse.serializer(), e) else null
            else -> null
        }
    }.getOrNull()

    /** The kinds the app answers from a card (blank: made here, or an older shape). Any other is shown plainly and counted, never left out. */
    private val ANSWERED_HERE = setOf("", "permission", "question", "merge", "choice", "failed", "raised")

    /** Whether its answers can be sent from the app: a `blocked` one is answered in the session itself, a kind the app doesn't know isn't answered from here. */
    fun answerable(d: Decision): Boolean = d.kind in ANSWERED_HERE

    /**
     * Whether [d] is answered from its card only, never from a notification
     * that says a line of it. A notification answers just what the tower
     * scored as low risk, says does nothing that can't be taken back
     * ([Decision.does], there and empty: a tower from before it says nothing),
     * and has no word that sounds like it. A card without a score is common,
     * and says nothing about its risk. A word too many costs a tap; one too
     * few could cost more. Not from [Decision.why]: the rule behind it is
     * careful, and says "it deploys" of a question that only reads.
     */
    fun needsLook(d: Decision): Boolean =
        d.kind == "merge" || d.scores?.risk != "low" || d.does != emptyList<String>() || severalQuestions(d) ||
            sequenceOf(d.title, d.titleFull, d.summary, d.detail, d.full, d.scores?.riskWhy, d.scores?.floorWhy)
                .plus(d.options.asSequence().flatMap { sequenceOf(it.label, it.why) })
                .filterNotNull().any(::saysSo)

    /** Several questions with one answer to all of them ("Green · Yes"): its title has the words of one only ("Which colour? (and 1 more)"). */
    fun severalQuestions(d: Decision): Boolean = listOfNotNull(d.title, d.titleFull).any { it.contains(MORE_ASKED) || it.contains(ANSWERED_THERE) }
    private val MORE_ASKED = Regex("""\(and \d+ more\b""")
    private val ANSWERED_THERE = Regex("""\banswered in the terminal\b""")

    private fun saysSo(text: String): Boolean = text.lowercase().split(NOT_A_WORD).any { w ->
        w in LOOK_WORDS || LOOK_STEMS.any { w.startsWith(it) && w.length - it.length <= 5 }
    }

    private val NOT_A_WORD = Regex("""[^\p{L}\p{N}]+""")
    private val LOOK_WORDS = setOf(
        "prod", "production", "key", "keys", "pay", "pays", "paid", "paying", "payment", "payments", "buy", "buying", "spend", "spends", "spending",
        "drop", "drops", "dropped", "dropping", "wipe", "wipes", "wiped", "wiping", "rm", "rmdir", "unlink", "discard", "discards", "force", "forced", "reset", "resets", "rebase",
        "ship", "ships", "shipped", "shipping", "live", "main", "master", "env", "apikey", "creds", "passwd", "sudo", "kill", "kills", "pkill", "killall",
    )
    /** Words by how they begin: "deploys", "deleting", "merged". */
    private val LOOK_STEMS = listOf(
        "merg", "deploy", "redeploy", "releas", "publish", "promot", "delet", "remov", "destroy", "truncat", "overwrit", "eras", "purg", "uninstall", "revok",
        "secret", "token", "password", "credential", "money", "billing", "invoic", "pric", "charg", "refund", "purchas", "migrat", "rollout", "rollback", "push",
        "lösch", "veröffentlich",
    )

    /**
     * The option of [d] that a notification's answer [label] is. By its
     * words, never by its place: the answers can have changed while the
     * notification was showing. A notification from before this version has
     * the first 40 characters only: good when just one answer begins so.
     */
    fun optionNamed(d: Decision, label: String): Int? {
        d.options.indexOfFirst { it.label == label }.takeIf { it >= 0 }?.let { return it }
        if (label.length != OLD_LABEL) return null
        return d.options.indices.singleOrNull { d.options[it].label.take(OLD_LABEL) == label }
    }
    private const val OLD_LABEL = 40

    /**
     * Where the answer the user read as [label], the [at]th on the card then,
     * stands in [now]: by its words, wherever it is, or by what it was called
     * first ([DecisionOption.was]), only at its own place, as the tower takes
     * it. Null when it is no answer any more, or could be two of them.
     */
    fun placeOf(now: Decision, label: String, at: Int?): Int? {
        val named = now.options.indices.filter { now.options[it].label == label }
        val was = at?.takeIf { now.options.getOrNull(it)?.was == label }
        val all = (named + listOfNotNull(was)).distinct()
        return all.singleOrNull() ?: at?.takeIf { it in named && was == null }
    }

    /** The same for [read]'s [i]th answer, and only while it sends what [read] said it does. */
    fun placeOf(now: Decision, read: Decision, i: Int): Int? {
        val label = read.options.getOrNull(i)?.label ?: return null
        return placeOf(now, label, i)?.takeIf { sentWith(now, it) == sentWith(read, i) }
    }

    /** The main queue: what is shown and counted (a muted space's decisions are in its own view only, one on hold under On hold only). */
    fun main(list: List<Decision>): List<Decision> = list.filterNot { it.muted || it.held }

    /**
     * What a queue and its On hold list are, from what the tower sent: a
     * decision that carries a hold is on hold wherever it was listed (a tower
     * can list one in `decisions` a moment before it moves it), and one in
     * `on_hold` without a hold too. Held ones newest hold first.
     */
    fun split(r: DecisionsResponse): Pair<List<Decision>, List<Decision>> {
        val held = r.onHold.map { if (it.hold == null) it.copy(hold = DecisionHold()) else it } + r.decisions.filter { it.held }
        return r.decisions.filterNot { it.held } to held.distinctBy { it.id }.sortedByDescending { it.hold?.sinceMs ?: 0 }
    }

    /** `{"reason": "…"}`, or `{}` without words. */
    fun holdBody(reason: String?): String = buildJsonObject { reason?.trim()?.takeIf { it.isNotEmpty() }?.let { put("reason", it) } }.toString()

    /** `{"why": "…"}`, or `{}`. */
    fun unholdBody(why: String?): String = buildJsonObject { why?.trim()?.takeIf { it.isNotEmpty() }?.let { put("why", it) } }.toString()

    /** Who put it on hold, in words: "you on the Mac", "you on a phone", "the tower", "the sandbox tower", "you in the terminal". */
    fun heldBy(by: String): String = when {
        by == "mac" -> "you on the Mac"
        by.startsWith("phone") -> "you on a phone"
        by == "tower" -> "the tower on your word"
        by.startsWith("tower-") -> "the ${by.removePrefix("tower-")} tower on your word"
        by == "cli" -> "you in the terminal"
        else -> by.ifBlank { "you" }
    }

    /** "3 sessions wait", "1 session waits", "Nothing is blocked". */
    fun stake(d: Decision): String = when (d.waiting) {
        0 -> "Nothing is blocked"
        1 -> "1 session waits"
        else -> "${d.waiting} sessions wait"
    }

    /** How long it has waited: "2 min", "1 h 5 min"; empty when the tower didn't say since when. */
    fun waited(d: Decision, now: Long): String {
        if (d.firstMs <= 0) return ""
        val min = ((now - d.firstMs) / 60_000).coerceAtLeast(0)
        return when {
            min < 1 -> "just now"
            min < 60 -> "$min min"
            min < 24 * 60 -> "${min / 60} h ${min % 60} min"
            else -> "${min / (24 * 60)} d"
        }
    }

    /** `weight = sessions waiting x minutes waited`, heaviest first, then the oldest: the queue's order. */
    fun order(list: List<Decision>, now: Long): List<Decision> {
        fun minutes(d: Decision) = ((now - d.firstMs) / 60_000).coerceAtLeast(0)
        return list.sortedWith(compareByDescending<Decision> { it.waiting * minutes(it) }.thenBy { if (it.firstMs > 0) it.firstMs else Long.MAX_VALUE })
    }

    /** Whether one of its PRs fails its checks: merging then takes a second, explicit yes. */
    fun failing(d: Decision): Boolean = d.prs.any { it.checks == "fail" || it.merge?.needsOverride != null }

    /** Branches whose merge ships to production. */
    fun isProd(base: String): Boolean = base.lowercase() in setOf("main", "master", "prod", "production", "release", "live")

    // A tower from before decisions: the same queue from its questions and its waiting PRs.

    /**
     * The queue as a tower without `/v1/decisions` would have it: each
     * question it leaves to the user, and the waiting PRs of one repo in one
     * space as one merge. [spaceOf] names a session's space.
     */
    fun fromLegacy(questions: List<Question>, prs: Collection<Pr>, spaceOf: (String) -> String?, now: Long): List<Decision> {
        // One just answered stays (as answered, a quiet line) until the tower closes it.
        val asked = questions.filter { it.decision == "escalate" }.map { ofQuestion(it, spaceOf(it.session).orEmpty()) }
        // Drafts, PRs whose review still runs and PRs their session is fixing wait for nobody: in no merge.
        val merges = prs.filter { it.waiting && PrsApi.readyForUser(it) }
            .groupBy { (it.space ?: spaceOf(it.session)).orEmpty() to it.repo }
            .map { (at, list) -> ofPrs(at.first, at.second, list) }
        return order(asked + merges, now)
    }

    /** A question set left to the user, as a decision. */
    fun ofQuestion(q: Question, space: String): Decision {
        val tab = q.tabs.singleOrNull()
        val recs = q.recommendationsFor(0)
        val options = when {
            tab == null -> emptyList()
            recs.isNotEmpty() -> recs.mapIndexed { i, r -> DecisionOption(r.label, r.why, pick = i == 0) }
            // The brain hasn't said yet (or never will): a short single choice is answered with its own options.
            !tab.multi && tab.options.size in 1..4 -> tab.options.map { DecisionOption(it.label, it.description) }
            else -> emptyList()
        }
        val permission = q.kind == "claude-permission" || q.kind == "codex-menu"
        return Decision(
            id = LEGACY_QUESTION + q.id,
            key = "question:" + q.id,
            kind = if (permission) "permission" else "question",
            space = space,
            sessions = listOf(DecisionSession(q.session, q.name.orEmpty())),
            waiting = 1,
            // A permission's own words ("Do you want to proceed?") say nothing without what it wants to run.
            title = if (permission || tab == null) q.title.ifBlank { q.headline } else q.headline,
            why = when {
                q.kind == "claude-plan" -> "Plan"
                permission -> "Permission"
                q.tabs.size > 1 -> "${q.tabs.size} questions"
                else -> "Question"
            },
            options = options,
            sends = options.mapIndexedNotNull { i, o -> typed(q, o.label)?.copy(choice = i) },
            questionId = q.id,
            firstMs = q.atMs,
            lastMs = q.atMs,
            state = when (q.status) {
                "answering", "queued" -> "answering"
                "answered" -> "answered"
                else -> "open"
            },
            detail = q.detail,
            error = q.error?.takeIf { q.status == "failed" },
            scores = q.scores,
        )
    }

    /** The answer option [label] of a legacy decision means for its question, or null when it has none (any more). */
    fun legacyChoice(q: Question, label: String): Choice? {
        val tab = q.tabs.singleOrNull() ?: return null
        q.recommendationsFor(0).firstOrNull { it.label == label }?.parsed?.let { return it }
        val i = tab.options.indexOfFirst { it.label == label }
        return if (i >= 0) Choice.Pick(i) else null
    }

    /**
     * What the answer [label] of [q]'s only question types or picks in the session's dialog, in the dialog's words, where that isn't
     * its label: the entry a tower gives its own cards ([Decision.sends]). Read from the very choice a press sends ([legacyChoice]).
     */
    private fun typed(q: Question, label: String): DecisionSends? {
        val options = q.tabs.singleOrNull()?.options ?: return null
        fun named(i: Int) = options.getOrNull(i)?.label?.trim()
        val text = when (val c = legacyChoice(q, label)) {
            is Choice.Pick -> named(c.index).orEmpty()
            is Choice.Several -> (c.options.mapNotNull(::named) + listOfNotNull(c.other)).joinToString(" \u00b7 ")
            is Choice.Own -> c.text
            is Choice.Spoken -> c.text
            null -> ""
        }
        // As the tower compares them: only line breaks, spaces and a full stop at the end can differ.
        fun flat(s: String) = s.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").trimEnd('.')
        return DecisionSends(tab = 0, label = label, text = text).takeIf { text.isNotBlank() && flat(text) != flat(label) }
    }

    /** The same as [sentWith] for the answer [label] of a question set that is on a card. */
    fun sentWith(q: Question, label: String): List<String> = listOfNotNull(typed(q, label)?.text)

    /** The waiting PRs of one repo in one space, as one merge decision: dev before main. */
    fun ofPrs(space: String, repo: String, prs: List<Pr>): Decision {
        val ordered = prs.sortedWith(compareBy<Pr>({ isProd(it.base) }, { it.number }))
        val sessions = ordered.filter { it.session.isNotBlank() }.distinctBy { it.session }.map { DecisionSession(it.session, it.name) }
        val first = ordered.first()
        return Decision(
            id = "$LEGACY_MERGE$space|$repo",
            key = "merge:$repo",
            kind = "merge",
            space = space,
            sessions = sessions,
            // Their sessions ended their turn: nothing is blocked, the merges wait.
            waiting = 0,
            title = if (ordered.size == 1) "Merge #${first.number}: ${first.title.ifBlank { first.id }}" else "${ordered.size} pull requests ready to merge",
            why = "Merge",
            prs = ordered.map { DecisionPr(it.repo, it.number, it.base, checks = checksWord(it.checks.state), prKey = it.id, title = it.title, link = it.url, session = it.session, merge = it.merge, score = it.score, validation = it.validation, impact = it.impact) },
            firstMs = ordered.minOf { if (it.foundMs > 0) it.foundMs else Long.MAX_VALUE }.takeIf { it != Long.MAX_VALUE } ?: 0,
            lastMs = ordered.maxOf { it.checkedMs },
            count = ordered.size,
        )
    }

    private fun checksWord(state: String): String = when (state) {
        "passing" -> "pass"
        "failing" -> "fail"
        "pending" -> "pending"
        "none" -> "none"
        else -> ""
    }

    /**
     * The 409 an answer or a dismissal gets when the decision is over already:
     * how it ended (`answered`, `dismissed`, `stopped`), or null for any other error.
     */
    fun closedBy(e: Throwable): String? = (e as? TowerApiException)?.takeIf { it.status == 409 && it.code == "closed" }?.let { it.word("state") ?: "answered" }

    /** Whether [now] wasn't asked anew since [seen]. What becomes of the user's own question on it doesn't ask anything anew. */
    fun sameAsking(seen: Decision, now: Decision): Boolean = seen.again?.atMs == now.again?.atMs || now.againIsTheirQuestion

    /** The user's answers that wait, oldest first: one for each card, the tower's own left out ([space]: those of it only). */
    fun waitingAnswers(all: List<WaitingAnswer>, space: String? = null): List<WaitingAnswer> =
        all.filter { !it.own && it.question.isNotEmpty() && (space == null || it.space.equals(space, ignoreCase = true)) }.distinctBy { it.target }

    /**
     * Whether [now] still asks what [seen] asked when its answer was tapped.
     * The same id can ask something else a moment later: closed and asked
     * again ([Decision.again]), another question, another command, or a risk
     * that turned out high. What was only added since (the whole title, the
     * message) changes nothing, nor do other words for the same question: the
     * tower keeps what was asked first in [Decision.asked], and its
     * [Decision.titleFull] has the new ones then.
     */
    fun sameQuestion(seen: Decision, now: Decision): Boolean {
        fun kept(a: String?, b: String?) = a.isNullOrBlank() || a.trim() == b?.trim()
        fun first(d: Decision) = d.asked?.takeIf { it.isNotBlank() } ?: d.titleFull?.takeIf { it.isNotBlank() }
        val title = if (first(seen) != null && first(now) != null) kept(first(seen), first(now)) else kept(seen.title, now.title)
        return seen.kind == now.kind && sameAsking(seen, now) && title && kept(told(seen), told(now)) && kept(seen.full, now.full) &&
            (now.scores?.high != true || seen.scores?.high == true)
    }

    /**
     * [Decision.detail] without what the tower put before it. When its
     * headline isn't the whole title, the rest of the title leads the detail:
     * all of it under other words, its cut-off end when it was only cut. What
     * comes after, a command above all, counts to the letter.
     */
    private fun told(d: Decision): String {
        val all = d.detail.trim()
        val whole = d.titleFull?.trim().orEmpty()
        val head = d.title.trim()
        if (whole.isEmpty() || whole == head) return all
        val start = head.removeSuffix("…")
        val end = if (whole.startsWith(start)) whole.removePrefix(start).trimStart(' ', ',', ';', ':') else null
        val lead = listOfNotNull(whole, end?.let { "…$it" }, end).firstOrNull { it.isNotEmpty() && (all == it || all.startsWith("$it\n\n")) } ?: return all
        return all.removePrefix(lead).trim()
    }

    /**
     * Whether [d] has [words], sent from here with no reply, as its answer:
     * true when it has them, or got them as a question of the user's; false
     * when it is open, was put away, or somebody else answered something
     * else; null when that can't be told. [asked]: the questions that stood on
     * it when they went (by their number), which prove nothing; null when
     * nobody knows which. (The answer to a question set names nobody, and has
     * each of its questions' answers behind the question's name: [names].
     * One put away with a phone's name on it had an answer from a phone going
     * in before: that name is written down first, and stays.)
     */
    fun took(d: Decision, words: String, asked: Set<Int>?, names: List<String> = emptyList()): Boolean? {
        val all = words.split("\n\n").filter(String::isNotBlank)
        if (all.isEmpty()) return null
        // (The words of several fields are one question, each on its own lines.)
        val theirs = d.askedBack.filter { a -> all.all { java.util.Collections.indexOfSubList(lines(a.words), lines(it)) >= 0 } }
        val answer = unmarked(d.answer)
        val parts = (if (d.questionId != null) parts(answer, names) else listOf(answer)).map(::plain)
        val over = d.state != "open" && d.state != "dismissed"
        return when {
            over && (if (d.questionId != null) all.all { plain(it) in parts } else parts.single() == plain(words)) -> true
            asked != null && theirs.any { it.n !in asked } -> true
            asked == null && theirs.isNotEmpty() -> null
            d.state == "dismissed" && d.by.startsWith("phone") -> null
            !over -> false
            d.questionId != null || d.by.isBlank() || d.by.startsWith("phone") -> null
            else -> false
        }
    }

    /** Whether the waiting answer [w] is [words]. A set's has a line for each question ("2. Bark; dry"): what was picked, then what was typed. */
    fun says(w: WaitingAnswer, words: String): Boolean {
        val raw = lines(unmarked(w.answer))
        val bare = raw.map { it.replace(Regex("^\\d+\\. "), "") }
        val all = words.split("\n\n").map(::lines).filter { it.isNotEmpty() }
        return all.isNotEmpty() && all.all { t -> listOf(raw, bare).any { java.util.Collections.indexOfSubList(it, t) >= 0 } || bare.any { it.endsWith("; " + t.joinToString(" ")) } }
    }

    /** An answer as it is compared with another: the tower writes some of its own buttons down in its words ("try again", "dropped"). */
    private fun plain(text: String): String = spaced(text).removeSuffix(".").lowercase().let { if (it == "drop it") "dropped" else it }

    /** An answer without what the tower writes to it for its files: "[Image #1] Like this [attached: /a/x.png]". */
    private fun unmarked(text: String): String {
        val at = text.lastIndexOf(" [attached: ").takeIf { it >= 0 && text.trimEnd().endsWith("]") } ?: return text
        return text.take(at).replace(Regex("^(\\[(Image|Video|File) #\\d+[^\\]]*] ?)+"), "")
    }

    private fun spaced(text: String): String = text.trim().replace(Regex("\\s+"), " ")
    private fun lines(text: String): List<String> = text.lines().map(::spaced).filter(String::isNotEmpty)

    /**
     * The answers in a set's [answer] ("Beds: The long one; Paths: No bark"),
     * whole: a name counts only where a question's answer can begin, and not
     * within another's name ("Beds" in "Beds: which one").
     */
    private fun parts(answer: String, names: List<String>): List<String> {
        val all = spaced(answer)
        val starts = names.map(::spaced).filter(String::isNotEmpty).distinct().flatMap { name ->
            generateSequence(all.indexOf("$name: ")) { all.indexOf("$name: ", it + 1) }.takeWhile { it >= 0 }
                .filter { it == 0 || all.startsWith("; ", it - 2) }.map { it to it + name.length + 2 }
        }.sortedWith(compareBy({ it.first }, { -it.second })).fold(emptyList<Pair<Int, Int>>()) { kept, s -> if (kept.isEmpty() || s.first >= kept.last().second) kept + s else kept }
        if (starts.firstOrNull()?.first != 0) return listOf(all)
        return starts.mapIndexed { i, (_, from) -> all.substring(from, starts.getOrNull(i + 1)?.let { it.first - 2 } ?: all.length) }
    }

    /** "It was answered already, on another screen or in its session." */
    fun closedWords(state: String): String = when (state) {
        "dismissed" -> "It was dismissed already."
        "stopped" -> "It's over: its sessions moved on."
        else -> "It was answered already, on another screen or in its session."
    }

    /** The question's id behind a decision's id made here, or null. */
    fun legacyQuestionId(id: String): String? = id.removePrefix(LEGACY_QUESTION).takeIf { id.startsWith(LEGACY_QUESTION) && it.isNotEmpty() }
}
