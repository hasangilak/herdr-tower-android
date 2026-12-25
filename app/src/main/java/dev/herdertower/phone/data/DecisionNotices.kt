package dev.herdertower.phone.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import dev.herdertower.phone.MainActivity
import dev.herdertower.phone.R
import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionsApi
import dev.herdertower.phone.tower
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The only notification the app posts: a decision the phone has not seen
 * yet, while the app isn't on screen, with its first two answers as
 * actions (none where one can merge, deploy or delete, or can't be read whole). Nothing else notifies: no finishes, no deliveries, no messages
 * between sessions. It goes when the decision is answered or closes, or
 * when the app comes on screen (its card shows there).
 */
class DecisionNotices internal constructor(
    /** Whether a notification may be posted now. */
    private val canPost: () -> Boolean,
    private val out: Out,
    private val seen: Seen,
) {
    constructor(context: Context) : this({ allowedOn(context) }, SystemOut(context), PrefsSeen(context))

    /** Where notifications go: the system's notification manager, or a test's list. */
    internal interface Out {
        fun post(d: Decision)
        fun cancel(id: String)
        /** The decisions whose notification shows now. */
        fun active(): Set<String>
        /** An answer from the notification didn't go in: say so on it. */
        fun failed(d: Decision, why: String) {}
        /** The decision showing changed (its count, its words, asked again): its notification is replaced, silently. */
        fun update(d: Decision) {}
    }

    /** The ids already seen, in the order seen, kept across restarts: a decision notifies once, also after the process was stopped. */
    internal interface Seen {
        fun load(): List<String>
        fun save(ids: List<String>)
    }

    private val known = LinkedHashSet(seen.load())

    /** What each notification showing says, by decision: one whose card changed is replaced (silently). */
    private val shownAs = mutableMapOf<String, String>()

    /**
     * Follows the decisions (every open one, a muted space's marked): one
     * whose id the phone has not seen notifies when it is open, not muted,
     * and the app is in the [background]. Every id goes into the seen set,
     * muted or not, whatever its state, and stays there: the same decision
     * asked again keeps its id, and a muted space's decision is never
     * notified, not when its space is unmuted either. A notification goes
     * when its decision is being answered, is muted, or leaves the list.
     * One per card id: a card that changes (its count, its words, asked
     * again with the same id) replaces its notification without a sound, and
     * never alerts again; only a new id, or one back from hold, does.
     */
    fun follow(all: List<Decision>, background: Boolean) {
        var changed = false
        for (d in all) {
            val new = known.add(d.id)
            // Back from hold: notified once, as a new one is, for each time it came back (the mark is kept with the seen ids).
            val back = d.back?.takeIf { it.atMs > 0 }?.let { known.add(backMark(d.id, it.atMs)) } == true
            // The user asked something on it and has the answer: news, once for each answer (another one to the same question can follow).
            val told = d.askedBack.filter { it.answered && known.add(askedMark(d.id, it)) }.isNotEmpty()
            changed = changed || new || back || told
            if (!d.open || d.muted || d.held) {
                if (!new) out.cancel(d.id)
                continue
            }
            val showing = out.active()
            if ((new || back || told && d.news != null) && background && canPost()) {
                out.post(d)
                shownAs[d.id] = face(d)
            } else if (d.id in showing && shownAs[d.id] != face(d) && canPost()) {
                out.update(d)
                shownAs[d.id] = face(d)
            }
        }
        val here = all.map { it.id }.toSet()
        (out.active() - here).forEach(out::cancel)
        shownAs.keys.retainAll(out.active())
        if (changed) {
            while (known.size > MAX_SEEN) known.remove(known.first())
            seen.save(known.toList())
        }
    }

    /** Let go from hold on this phone: its coming back is no news here. */
    fun seenBack(d: Decision) {
        known.add(d.id)
        val at = d.back?.atMs?.takeIf { it > 0 } ?: return seen.save(known.toList())
        known.add(backMark(d.id, at))
        seen.save(known.toList())
    }

    /** The app came on screen: the cards show there. */
    fun clearAll() {
        out.active().forEach(out::cancel)
    }

    /** The decisions whose notification shows now: while any does, the phone keeps checking whether they are over. */
    fun showing(): Set<String> = out.active()

    /** Answered from its notification: it goes at once, before the queue says so. */
    fun answered(id: String) {
        out.cancel(id)
    }

    /** An answer from the notification failed: the notification stays and says why. */
    fun failed(d: Decision, why: String) {
        if (canPost()) out.failed(d, why)
    }

    /** Unpaired, or paired with another tower: its decisions are gone, and one with the same id notifies again. */
    fun forget() {
        clearAll()
        known.clear()
        seen.save(emptyList())
    }

    private class PrefsSeen(context: Context) : Seen {
        private val prefs = context.getSharedPreferences("decision_notices", Context.MODE_PRIVATE)
        // In order, one id a line (a string set keeps no order, and the oldest are the ones to drop).
        override fun load(): List<String> = prefs.getString("seen_ids", null)?.split('\n')?.filter { it.isNotBlank() }
            ?: prefs.getStringSet("seen", emptySet()).orEmpty().toList()
        override fun save(ids: List<String>) = prefs.edit {
            putString("seen_ids", ids.joinToString("\n"))
            remove("seen")
        }
    }

    /** Posts through the system's notification manager. */
    private class SystemOut(private val context: Context) : Out {
        private val nm = context.getSystemService(NotificationManager::class.java)

        override fun cancel(id: String) {
            nm?.cancel(TAG + id, NOTE_ID)
        }

        override fun active(): Set<String> =
            runCatching { nm?.activeNotifications.orEmpty().mapNotNull { it.tag?.takeIf { t -> t.startsWith(TAG) }?.removePrefix(TAG) }.toSet() }.getOrDefault(emptySet())

        override fun post(d: Decision) = show(d, null)

        override fun failed(d: Decision, why: String) = show(d, why)

        override fun update(d: Decision) = show(d, null, silent = true)

        private fun show(d: Decision, failure: String?, silent: Boolean = false) {
            channel()
            val open = PendingIntent.getActivity(
                context, d.id.hashCode(),
                Intent(context, MainActivity::class.java).setAction(ACTION_OPEN).putExtra(EXTRA_ID, d.id).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val news = d.news.takeIf { failure == null }
            val text = failure?.let { dev.herdertower.phone.ui.DecisionModel.said("Couldn't answer", it) } ?: news?.let(::says) ?: brief(d)
            val b = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_tower)
                .setContentTitle(news?.let(::asked) ?: d.title.ifBlank { "A decision waits for you" })
                .setContentText(text)
                // Opened out: the whole decision once (the title's one line cuts a long one short), what it's about, what waits on it.
                .setStyle(NotificationCompat.BigTextStyle().setBigContentTitle(if (news != null) "Your question is answered" else bigTitle(d)).bigText(if (news != null) newsText(d) else bigText(d, failure?.let { text })))
                .setSubText(d.space.takeIf { it.isNotBlank() })
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                // On a locked screen: that a decision waits, not which (it can be about private work),
                // unless the phone is set to show everything there.
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(
                    NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_tower)
                        .setContentTitle(if (news != null) "Your question is answered" else "A decision waits for you").setCategory(NotificationCompat.CATEGORY_REMINDER).build(),
                )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                // Replaced (a failure said, the card changed): no sound, no buzz, no peek.
                .setOnlyAlertOnce(failure != null || silent)
                .setSilent(silent)
                .setContentIntent(open)
                .setAutoCancel(true)
            actions(d, ::readable).forEach { (index, label) ->
                val answer = PendingIntent.getBroadcast(
                    context, (d.id + "#" + index).hashCode(),
                    Intent(context, Receiver::class.java).setAction(ACTION_ANSWER).putExtra(EXTRA_ID, d.id).putExtra(EXTRA_LABEL, d.options[index].label).putExtra(EXTRA_QUESTION, d.questionId).putExtra(EXTRA_SINCE, android.os.SystemClock.elapsedRealtime()),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                // An answer is the user's own: on a locked phone it asks for the unlock first.
                b.addAction(NotificationCompat.Action.Builder(0, label, answer).setAuthenticationRequired(true).build())
            }
            b.addAction(0, OPEN, open)
            // Swiped away (or Clear all): the decision is dismissed on the tower too, so it doesn't wait there. An answer that was read is
            // only read: its card stays.
            if (swipeDismisses(d)) b.setDeleteIntent(
                PendingIntent.getBroadcast(
                    context, (d.id + "#discard").hashCode(),
                    Intent(context, Receiver::class.java).setAction(ACTION_DISCARD).putExtra(EXTRA_ID, d.id),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            nm?.notify(TAG + d.id, NOTE_ID, b.build())
        }

        /**
         * Whether the system shows these answers and "Open" whole. It gives a notification's buttons one row, a line for
         * each, and cuts what doesn't fit with "…". Measured as it lays them out, at the user's letter size on the phone's
         * narrow side, with a tenth to spare for a maker's own letters.
         */
        private fun readable(labels: List<String>): Boolean {
            val res = context.resources
            val dp = res.displayMetrics.density
            val ink = Paint().apply {
                textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, res.displayMetrics)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            return rowFits((labels + OPEN).map { ink.measureText(it) / dp }, res.configuration.smallestScreenWidthDp.toFloat())
        }

        private fun channel() {
            if (nm?.getNotificationChannel(CHANNEL) != null) return
            nm?.createNotificationChannel(NotificationChannel(CHANNEL, "Decisions", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "A decision only you can make. Nothing else notifies."
            })
            // From before the queue: questions and PRs each had their own.
            runCatching { nm?.deleteNotificationChannel("questions") }
            runCatching { nm?.deleteNotificationChannel("prs") }
        }
    }

    /** An answer tapped on a notification: sent in the background, the notification gone when it went in. */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_DISCARD) return discard(context, intent)
            if (intent.action != ACTION_ANSWER) return
            val id = intent.getStringExtra(EXTRA_ID) ?: return
            val label = intent.getStringExtra(EXTRA_LABEL)?.takeIf { it.isNotBlank() } ?: return
            // Since when it stood there (this clock runs on while the phone sleeps; after a restart no notification is left).
            val shownMs = intent.getLongExtra(EXTRA_SINCE, -1).takeIf { it >= 0 }?.let { android.os.SystemClock.elapsedRealtime() - it }
            val pending = goAsync()
            val session = context.tower.session
            session.scope.launch {
                try {
                    session.answerFromNotice(id, label, shownMs, question = intent.getStringExtra(EXTRA_QUESTION))
                } finally {
                    pending.finish()
                }
            }
        }

        /** The notification was swiped away: dismiss the decision on the tower. Nothing is posted again if that fails. */
        private fun discard(context: Context, intent: Intent) {
            val id = intent.getStringExtra(EXTRA_ID) ?: return
            val pending = goAsync()
            val session = context.tower.session
            session.scope.launch {
                try {
                    withTimeoutOrNull(9_000) { session.discardFromNotice(id) }
                } finally {
                    pending.finish()
                }
            }
        }
    }

    companion object {
        /** A notification's tag is this and the decision's id (so the ones showing can be listed). */
        private const val TAG = "decision:"
        private const val NOTE_ID = 1
        private const val CHANNEL = "decisions"
        private const val MAX_SEEN = 1000
        /** About what fits the notification's title line. */
        private const val TITLE_FITS = 30
        /** The most letters of an answer on a button, however wide the screen is. */
        private const val LABEL_FITS = 40
        private const val OPEN = "Open"
        private const val DETAIL_FITS = 240
        const val ACTION_OPEN = "dev.herdertower.phone.DECISION"
        const val ACTION_ANSWER = "dev.herdertower.phone.DECISION_ANSWER"
        const val ACTION_DISCARD = "dev.herdertower.phone.DECISION_DISCARD"
        const val EXTRA_ID = "decision"
        const val EXTRA_LABEL = "label"
        const val EXTRA_QUESTION = "question"
        const val EXTRA_SINCE = "since"

        /** "Production data · 3 sessions wait". That nothing waits on it is only worth saying when there is no reason to give. */
        fun line(d: Decision): String =
            d.fromHold?.why?.takeIf { it.isNotBlank() }?.let { "Back from hold: $it" }
                ?: d.again?.why?.trim()?.trimEnd('.')?.takeIf { it.isNotBlank() }
                ?: listOf(d.why.trim().replaceFirstChar { it.uppercase() }, if (d.waiting > 0 || d.why.isBlank()) DecisionsApi.stake(d) else "", if (d.count > 1) "asked ${d.count}×" else "").filter { it.isNotBlank() }.joinToString(" · ")

        /** Whether swiping [d]'s notification away dismisses [d]: not when it tells the user what they asked. They read it, that is all. */
        fun swipeDismisses(d: Decision): Boolean = d.news == null

        /** "You asked: is it tested?" */
        fun asked(a: AskedBack): String = "You asked: ${a.words.trim().replace(Regex("\\s+"), " ")}"

        /** "The tower: Yes, on two phones." */
        fun says(a: AskedBack): String = (a.by.trim().replaceFirstChar { it.uppercase() }.takeIf { it.isNotEmpty() }?.let { "$it: " } ?: "") + a.answer.trim()

        /** Opened out: every question of the user's that has its answer, the latest first, then the card it is about. */
        fun newsText(d: Decision): String =
            (d.askedBack.filter { it.answered }.sortedByDescending { it.answeredMs ?: 0 }.take(3).map { asked(it) + "\n" + says(it) } + d.title.trim()).filter { it.isNotEmpty() }.joinToString("\n\n")

        /** Under the title, in one line: what it is about when the tower says it (a command: what it does, else the command), else why and what waits. */
        fun brief(d: Decision): String =
            if (d.back != null || d.again != null) line(d)
            else d.summary.trim().ifEmpty { if (d.kind == "permission") d.detail.trim().lineSequence().firstOrNull().orEmpty() else "" }.ifEmpty { line(d) }

        /** Opened out, the title when it fits its line; a longer one leads the text, whole, so it isn't there twice. */
        fun bigTitle(d: Decision): String = d.title.ifBlank { "A decision waits for you" }.takeIf { it.length <= TITLE_FITS } ?: "Needs your answer"

        /** Opened out: the whole question, what it's about, a command word for word, and why it's the user's and what waits; or why an answer didn't go in. */
        fun bigText(d: Decision, failure: String? = null): String = listOf(
            d.title.takeIf { it.length > TITLE_FITS }.orEmpty(),
            failure.orEmpty(),
            d.summary.trim(),
            if (d.summary.isBlank() || d.kind == "permission") d.detail.trim().take(DETAIL_FITS) else "",
            line(d),
        ).filter { it.isNotBlank() }.joinToString("\n")

        /** What a notification shows of [d], its answers too: when this changes, it is replaced. */
        internal fun face(d: Decision): String =
            listOf(d.title, d.detail, d.summary, d.why, d.count, d.waiting, d.again?.why, d.again?.atMs, d.back?.why, d.options.map { it.label }, actions(d), d.questionId).joinToString("\u0000")

        /** The seen set's mark for the answer to a question of the user's: by its number and when it was answered. */
        internal fun askedMark(id: String, a: AskedBack) = "$id@asked:${a.n}:${a.answeredMs}"

        /** The seen set's mark for a decision back from hold at [atMs]. */
        internal fun backMark(id: String, atMs: Long) = "$id@back:$atMs"

        /**
         * The answers a notification offers: the first two as the card shows
         * them (the tower's pick first), each with its index. None for one that needs a look first (its card says
         * what it would do first, in the app), for a decision with nothing to pick, or for one that answers a question of
         * the user's: who asked first reads that, then decides. And none when one of them can't be read whole on its
         * button ([readable]): what is cut off can be the "but keep the backup", so its card is opened instead. Nor when one of them sends
         * more than it says: that is read on the card first.
         */
        fun actions(d: Decision, readable: (List<String>) -> Boolean = { true }): List<Pair<Int, String>> {
            if (!DecisionsApi.answerable(d) || DecisionsApi.needsLook(d) || d.news != null) return emptyList()
            val two = DecisionsApi.answerOrder(d).filter { d.options[it].label.isNotBlank() }.take(2).map { it to d.options[it].label.trim().replace(Regex("\\s+"), " ") }
            if (two.any { DecisionsApi.sendsOf(d, it.first).isNotEmpty() }) return emptyList()
            val words = two.map { it.second }
            return if (words.all { it.length <= LABEL_FITS } && words.distinct().size == words.size && readable(words)) two else emptyList()
        }

        /** Whether buttons with words this wide fit in a notification's row on a screen [screen] wide, all in dp. */
        internal fun rowFits(words: List<Float>, screen: Float): Boolean = words.sumOf { maxOf(it + 24.0, 48.0) + 4.0 } <= (screen - 48) * 0.9

        /**
         * Whether a notification may be posted: the app's notifications on,
         * and from Android 13 (API 33) the POST_NOTIFICATIONS permission.
         * Below 33 that permission doesn't exist: it always reads as denied
         * there, so it mustn't be asked about.
         */
        fun allowed(sdk: Int, notificationsOn: Boolean, permissionGranted: Boolean): Boolean =
            notificationsOn && (sdk < 33 || permissionGranted)

        fun allowedOn(context: Context): Boolean = runCatching {
            allowed(
                Build.VERSION.SDK_INT,
                NotificationManagerCompat.from(context).areNotificationsEnabled(),
                Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
            )
        }.getOrDefault(false) // no notification service to ask: nothing is posted, and the queue is still followed
    }
}
