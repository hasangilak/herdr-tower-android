package dev.herdertower.phone.ui

import dev.herdertower.phone.api.MergeConfirm
import dev.herdertower.phone.api.MergeResult
import dev.herdertower.phone.api.Pr
import dev.herdertower.phone.api.TowerApiException
import dev.herdertower.phone.api.UnreachableException

/** What a PR chip says, in words (the chip and the merge sheet draw these). */
object PrModel {
    enum class Tone { Pending, Good, Bad, Quiet }

    /**
     * Where it stands: open, waiting for you, a draft, its review still
     * running, being fixed by its session (conflicts, or behind its base),
     * merged, closed. Only Waiting is the user's to merge.
     */
    enum class Phase { Open, Waiting, Draft, InReview, Fixing, Merged, Closed, Unknown }

    fun phase(pr: Pr): Phase = when (pr.state) {
        "merged" -> Phase.Merged
        "closed" -> Phase.Closed
        "open" -> when {
            pr.draft -> Phase.Draft
            fixing(pr) -> Phase.Fixing
            pr.review?.running == true -> Phase.InReview
            pr.waiting -> Phase.Waiting
            else -> Phase.Open
        }
        else -> Phase.Unknown
    }

    /** What keeps it from merging that its session fixes, as the tower reads it: `conflicts`, `behind`, or null. */
    fun trouble(pr: Pr): String? = dev.herdertower.phone.api.PrsApi.trouble(pr)

    /** Its session is fixing it now (asked, not back with the user): the tower's, not the user's, until it merges cleanly. */
    fun fixing(pr: Pr): Boolean = dev.herdertower.phone.api.PrsApi.fixing(pr)

    /** "Being fixed by eyzflow: resolving its conflicts with dev.", or once it came back "Not fixed: … Yours to look at."; null otherwise. */
    fun fixLine(pr: Pr): String? {
        val f = pr.fix ?: return null
        if (!pr.open || pr.draft) return null
        f.back?.takeIf { it.isNotBlank() }?.let { return if (trouble(pr) != null) "Not fixed: ${it.trimEnd('.')}. Yours to look at." else null }
        if (!fixing(pr)) return null
        val who = f.toName.ifBlank { f.to }.ifBlank { "its session" }
        val base = pr.base.ifBlank { "its base" }
        val doing = if (f.what == "conflicts" || trouble(pr) == "conflicts") "resolving its conflicts with $base" else "bringing it up to date with $base"
        return "Being fixed by $who: $doing."
    }

    /**
     * What the merge sheet's resolve button says, or null when it isn't
     * offered: "Resolve conflicts" for a PR that conflicts with its base,
     * "Bring up to date" for one only behind it; when the tower has the
     * action ([supported]), no session is on it, and it wasn't just asked
     * from here ([step]). It takes the greyed-out Merge's place when the
     * merge is blocked, and sits beside Merge when it isn't (only behind).
     */
    fun resolveOffer(pr: Pr, supported: Boolean, step: ResolveStep?): String? {
        if (!supported || step is ResolveStep.Asked || !dev.herdertower.phone.api.PrsApi.resolvable(pr)) return null
        return if (trouble(pr) == "behind") "Bring up to date" else "Resolve conflicts"
    }

    /** After the tap: the tower's line ("Being fixed by shop: resolving its conflicts with dev."), else one of ours; "already" when a session was on it. */
    fun resolvedLine(r: dev.herdertower.phone.api.PrResolved, pr: Pr): String {
        r.line?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val who = r.fix?.toName?.ifBlank { r.fix.to }?.ifBlank { null } ?: "its session"
        val base = pr.base.ifBlank { "its base" }
        return if (r.asked) "Asked $who to resolve its conflicts with $base. It's yours to merge once it merges cleanly."
        else "$who is on it already: nothing was sent twice."
    }

    /** Why it couldn't be asked: the tower's words (409 not_resolvable says which), else what went wrong. */
    fun resolveFailed(e: Throwable): String =
        if (e is dev.herdertower.phone.api.TowerApiException && e.code == "not_resolvable") "Couldn't ask for it: ${e.message.orEmpty().trimEnd('.')}."
        else "Couldn't ask for it: ${dev.herdertower.phone.data.TowerSession.describe(e)}"

    /** Ready for the user's merge: open, not a draft, its review over, nothing its session is fixing. */
    fun readyForUser(pr: Pr): Boolean = dev.herdertower.phone.api.PrsApi.readyForUser(pr)

    /** "PR #12 · owner/app". */
    fun heading(pr: Pr): String = buildString {
        append(if (pr.number > 0) "PR #${pr.number}" else "PR")
        if (pr.repo.isNotBlank()) append(" · ${pr.repo}")
    }

    /** "dev → main". */
    fun branches(pr: Pr): String = when {
        pr.base.isBlank() -> ""
        pr.head.isBlank() -> "into ${pr.base}"
        else -> "${pr.head} → ${pr.base}"
    }

    /** The checks in a few words, and how they look. */
    fun checks(pr: Pr): Pair<String, Tone> {
        val c = pr.checks
        return when (c.state) {
            "passing" -> (if (c.total > 0) "Checks passing (${c.total})" else "Checks passing") to Tone.Good
            "failing" -> {
                val names = c.failing.take(2).joinToString(", ")
                val more = (c.failing.size - 2).takeIf { it > 0 }?.let { " and $it more" }.orEmpty()
                (if (names.isEmpty()) "Checks failing" else "Failing: $names$more") to Tone.Bad
            }
            "pending" -> {
                val done = (c.total - c.pending.size).coerceAtLeast(0)
                (if (c.total > 0) "Checks running ($done of ${c.total} done)" else "Checks running") to Tone.Pending
            }
            "none" -> "No checks" to Tone.Quiet
            else -> "Checks not known yet" to Tone.Quiet
        }
    }

    /** Whether it merges cleanly; null once it's merged or closed (it doesn't matter then). */
    fun mergeable(pr: Pr): Pair<String, Tone>? = if (!pr.open) null else when (pr.mergeable) {
        "mergeable" -> "No conflicts" to Tone.Good
        "conflicting" -> "Conflicts with ${pr.base.ifBlank { "its base" }}" to Tone.Bad
        else -> "Checking for conflicts" to Tone.Pending
    }

    /** Its checks and its conflicts for the merge sheet, without the one that [look]'s red notice says already. */
    fun stand(pr: Pr, look: MergeConfirm?): List<Pair<String, Tone>> = listOfNotNull(
        checks(pr).takeUnless { it.second == Tone.Bad && look?.needsOverride != null },
        mergeable(pr)?.takeUnless { it.second == Tone.Bad && look?.blocked?.contains("conflict", ignoreCase = true) == true },
    )

    /** "Merged into main from the Mac", "Closed". */
    fun closedLine(pr: Pr): String? = when (pr.state) {
        "merged" -> "Merged" + (if (pr.base.isNotBlank()) " into ${pr.base}" else "") + when {
            pr.mergedBy == null -> ""
            pr.mergedBy == "mac" -> " from the Mac"
            pr.mergedBy == "github" -> " on GitHub"
            pr.mergedBy == "tower" -> " by the tower"
            pr.mergedBy.startsWith("phone:") -> " from a phone"
            else -> ""
        }
        "closed" -> "Closed without merging"
        else -> null
    }

    /** The merged chip's pill: "Merged by the tower" when the tower merged it itself (auto-merge), else "Merged". */
    fun mergedPill(pr: Pr): String = if (pr.mergedBy == "tower") "Merged by the tower" else "Merged"

    /** The review score's line and whether it needs review (amber) or is low risk (cyan); null without a score. */
    fun score(s: dev.herdertower.phone.api.PrScore?): Pair<String, Boolean>? =
        s?.line?.takeIf { it.isNotBlank() }?.let { it to s.needsReview }

    /** The same for a card: what needs the user's eyes, without the files in brackets (they are in the merge sheet's warning). */
    fun scoreShort(s: dev.herdertower.phone.api.PrScore?): Pair<String, Boolean>? = score(s)?.let { (line, needs) ->
        val out = StringBuilder()
        var depth = 0
        line.forEach { c ->
            when {
                c == '(' -> if (depth++ == 0) out.setLength(out.trimEnd().length)
                c == ')' && depth > 0 -> depth--
                depth == 0 -> out.append(c)
            }
        }
        out.toString() to needs
    }

    /** A branch or a path as it may break over lines: after its own separators, not in the middle of a word. */
    fun breakable(s: String): String = s.replace(Regex("""([-/_.])(?=\w)"""), "$1\u200B")

    /** The tower tried to merge it itself and couldn't: why. */
    fun autoFailed(pr: Pr): String? = pr.auto?.takeIf { it.state == "failed" && pr.open }?.let { "The tower couldn't merge it" + (it.why?.let { w -> ": $w" } ?: "") }

    /** Whether the Merge button shows (an open PR), and if it works: null, or why not. */
    fun mergeButton(pr: Pr): MergeButton? = when {
        !pr.open -> null
        pr.merge.can && pr.merge.blocked == null -> MergeButton(true, null)
        else -> MergeButton(false, pr.merge.blocked ?: "It can't be merged now.")
    }

    data class MergeButton(val enabled: Boolean, val why: String?)

    /** Branches whose merge ships to production (as the tower's `is_prod`). */
    fun isProd(base: String): Boolean = base.lowercase() in setOf("main", "master", "prod", "production", "release", "live")

    /** What a screen reader says for the whole chip. */
    fun describe(pr: Pr): String = buildList {
        add(heading(pr) + ": " + pr.title.ifBlank { "untitled" })
        branches(pr).takeIf { it.isNotEmpty() }?.let { add(it.replace("→", "into")) }
        when (phase(pr)) {
            Phase.Waiting -> add("waiting for you")
            Phase.Draft -> add("a draft")
            Phase.InReview -> add("its review still runs")
            Phase.Fixing -> add("being fixed by its session")
            else -> {}
        }
        closedLine(pr)?.let { add(it) } ?: run {
            add(checks(pr).first)
            mergeable(pr)?.let { add(it.first) }
        }
        score(pr.score)?.let { add(it.first) }
        ValidationModel.line(pr.validation)?.let { add(it) }
        pr.impact?.let { add(ImpactModel.line(it)) }
    }.joinToString(", ")

    /** The warnings the sheet shows: the tower's, and the production one first even if an older tower didn't send it. */
    fun warnings(base: String, given: List<String>): List<String> {
        val prod = isProd(base) && given.none { it.contains("into $base", ignoreCase = true) }
        return (if (prod) listOf("It merges into $base: that ships to production.") else emptyList()) + given
    }

    /**
     * [warnings] without what a breaking change's own box says already: its
     * line goes, and "Needs review" keeps its other reasons ("a migration
     * (…); a breaking change (…)" -> "a migration (…)"), or goes with its only one.
     */
    fun withoutBreaking(warnings: List<String>): List<String> = warnings.mapNotNull { w ->
        if (w.trimStart().startsWith("Breaking change", ignoreCase = true)) return@mapNotNull null
        val head = "Needs review: "
        if (!w.startsWith(head)) return@mapNotNull w
        val reasons = mutableListOf(StringBuilder())
        var deep = 0
        w.removePrefix(head).forEach { c ->
            if (c == '(') deep++ else if (c == ')') deep--
            if (c == ';' && deep <= 0) reasons += StringBuilder() else reasons.last().append(c)
        }
        // A bracket that never closes (words cut at their length): where the reason ends can't be told, so all of it stays.
        if (deep > 0) return@mapNotNull w
        val rest = reasons.map { it.trim().toString() }.filterNot { it.startsWith("a breaking change") }
        if (rest.isEmpty()) null else head + rest.joinToString("; ")
    }

    /**
     * What a merge step on [pr] was taken against (the tower's
     * `Pr::merge_print`): its commit, its state, draft or not, whether it
     * merges cleanly, its checks (and which fail) and its review. Any change
     * and the step no longer holds.
     */
    fun mergePrint(pr: Pr): String =
        listOf(pr.headSha, pr.state, pr.draft, pr.mergeable, pr.checks.state, pr.checks.failing.joinToString(","), pr.review?.status.orEmpty()).joinToString("|")

    /** What changed on a PR between [was] and [now], in a few words ("its checks pass now"), the first that did. */
    fun changed(was: Pr, now: Pr): String = when {
        was.state != now.state -> when (now.state) {
            "merged" -> "it was merged"
            "closed" -> "it was closed"
            else -> "it is ${now.state.ifBlank { "unknown" }} now"
        }
        was.checks.state != now.checks.state || was.checks.failing != now.checks.failing -> when (now.checks.state) {
            "passing" -> "its checks pass now"
            "failing" -> if (was.checks.state == "failing") "other checks fail now" else "a check fails now"
            "pending" -> "its checks run again"
            else -> "its checks changed"
        }
        was.headSha != now.headSha -> "a new commit came"
        was.mergeable != now.mergeable -> when (now.mergeable) {
            "conflicting" -> "it conflicts now"
            "mergeable" -> "it merges cleanly now"
            else -> "GitHub works out its conflicts again"
        }
        was.draft != now.draft -> if (now.draft) "it is a draft now" else "it is ready for review now"
        else -> "its review changed"
    }

    /** "Squash and merge", "Rebase and merge", "Merge commit". */
    fun method(m: String): String = when (m) {
        "squash" -> "Squash and merge"
        "rebase" -> "Rebase and merge"
        "merge" -> "Merge commit"
        else -> "The repo's default"
    }
}

/**
 * Merging a PR from the phone, as the tower wants it: look first (confirm),
 * then merge with that look's token; failing checks need a second, explicit
 * yes. Pure: the sheet runs the calls and feeds their results back in, so
 * every path is a test.
 */
sealed interface MergeStep {
    /** Asking the tower (and GitHub) what merging would do; [last] stays on screen meanwhile (no blank flicker). */
    data class Looking(val last: MergeConfirm? = null, val note: String? = null) : MergeStep

    /** What it would do, with the token; [at] is when it came (this phone's clock). */
    data class Ready(val confirm: MergeConfirm, val at: Long, val note: String? = null) : MergeStep {
        /** Merge can't go ahead at all: why. */
        val blocked: String? get() = confirm.blocked ?: if (!confirm.can) "It can't be merged now." else null
    }

    /**
     * Checks fail: the second yes ("the failure is unrelated") before it
     * merges. [at] is when the look came, [asked] when this was put on the screen.
     */
    data class Override(val confirm: MergeConfirm, val at: Long, val asked: Long = at) : MergeStep

    data class Merging(val confirm: MergeConfirm, val override: Boolean, /** How long the button had stood still when it was pressed. */ val shownMs: Long? = null) : MergeStep

    data class Merged(val pr: Pr?) : MergeStep

    /** It didn't go: why, and the details last seen. Retrying always looks again (a token is used up by any try). */
    data class Failed(val message: String, val last: MergeConfirm?) : MergeStep

    companion object {
        /** A token is good for two minutes: a little less here, the clocks and the trip there differ. */
        const val TOKEN_MS = 2 * 60_000L - 10_000L

        /**
         * A button takes no tap this soon after it came up. "Merge anyway"
         * comes up right where Merge was: the second tap of a double tap was
         * the second yes, and merged a PR with failing checks into production.
         */
        const val SETTLE_MS = STILL_MS

        /** Whether a button that came up at [since] is too new to be meant (a clock set back doesn't lock it). */
        private fun tooSoon(since: Long, now: Long) = now - since in 0 until SETTLE_MS

        fun looked(c: MergeConfirm, now: Long, note: String? = null): MergeStep = Ready(c, now, note)

        fun lookFailed(e: Throwable, last: MergeConfirm?): MergeStep = Failed(
            when {
                e is TowerApiException && e.code == "no_pr" -> "The tower doesn't know this PR any more."
                e is TowerApiException && e.code == "github" -> "The Mac couldn't ask GitHub: ${e.message}"
                e is UnreachableException -> "Couldn't reach the tower: ${e.message}"
                else -> e.message ?: "Couldn't look at it."
            },
            last,
        )

        /** Merge tapped on [s]: the second yes when checks fail, else merging; an old look is renewed first. */
        fun mergeTapped(s: Ready, now: Long, shownMs: Long? = null): MergeStep = when {
            s.blocked != null || tooSoon(s.at, now) -> s
            now - s.at > TOKEN_MS -> Looking(s.confirm, "That look was over two minutes old: looked again. Check it, then merge.")
            s.confirm.needsOverride != null -> Override(s.confirm, s.at, asked = now)
            else -> Merging(s.confirm, false, shownMs)
        }

        /** The second yes: a tap of its own, never the end of the tap that asked for it. */
        fun overrideTapped(s: Override, now: Long, shownMs: Long? = null): MergeStep = when {
            tooSoon(s.asked, now) -> s
            now - s.at > TOKEN_MS -> Looking(s.confirm, "That look was over two minutes old: looked again. Check it, then merge.")
            else -> Merging(s.confirm, true, shownMs)
        }

        /**
         * The PR changed under [s] (it was [was] when the step was taken, it
         * is [now]): a merge under way, done, or a look under way holds; any
         * other step (Merge anyway, the look's Merge, a failure) only while
         * the PR is as it was (`PrModel.mergePrint`). Else it looks again, so
         * the buttons come from the PR as it is now: CI fixed, no more
         * "Merge anyway" (20 Nov: one kept it after "checks pass").
         */
        fun afterPrChange(s: MergeStep, was: Pr?, now: Pr?): MergeStep = when {
            s is Looking || s is Merging || s is Merged -> s
            was == null || (now != null && PrModel.mergePrint(was) == PrModel.mergePrint(now)) -> s
            else -> Looking(shown(s), "PR #${now?.number ?: was.number} changed since you looked: ${if (now == null) "the tower doesn't list it any more" else PrModel.changed(was, now)}. Looked again.")
        }

        /** Words went from its merge card to the PR's session: a step taken before is over (not a merge under way); it looks again. */
        fun afterWords(s: MergeStep): MergeStep = when (s) {
            is Looking, is Merging, is Merged -> s
            else -> Looking(shown(s), "More was asked of its session: looked again. What it changes isn't in yet.")
        }

        /** The look a step shows. */
        fun shown(s: MergeStep): MergeConfirm? = when (s) {
            is Looking -> s.last
            is Ready -> s.confirm
            is Override -> s.confirm
            is Merging -> s.confirm
            is Failed -> s.last
            is Merged -> null
        }

        /** How many words went from merge cards to [prKey]'s session (a note for all of a card's PRs counts for each). */
        fun wordsOn(decisions: List<dev.herdertower.phone.api.Decision>, prKey: String): Int =
            decisions.filter { d -> d.kind == "merge" && d.prs.any { it.key == prKey } }
                .sumOf { d -> d.notes.count { it.prs.isEmpty() || prKey in it.prs } }

        fun merged(r: MergeResult): MergeStep = Merged(r.pr)

        fun mergeFailed(e: Throwable, s: Merging): MergeStep = Failed(
            when {
                e is TowerApiException -> when (e.code) {
                    "bad_token" -> "The go-ahead ran out or was used already. Look again, then merge."
                    "changed" -> "New commits came since you looked: look again before merging."
                    "needs_override" -> "Checks fail: it needs your second yes. Look again."
                    "blocked" -> e.message.ifBlank { "It can't be merged now." }
                    "merge_failed" -> "GitHub didn't merge it: ${e.message}"
                    else -> e.message
                }
                // The request may have reached the Mac: looking again shows whether it merged.
                e is UnreachableException -> "Couldn't reach the tower: ${e.message} Look again to see whether it merged."
                else -> e.message ?: "It didn't merge."
            },
            s.confirm,
        )
    }
}
