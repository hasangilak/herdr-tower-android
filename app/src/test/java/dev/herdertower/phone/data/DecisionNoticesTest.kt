package dev.herdertower.phone.data

import dev.herdertower.phone.api.DecisionBack
import dev.herdertower.phone.api.AskedBack
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionOption
import dev.herdertower.phone.api.DecisionPr
import dev.herdertower.phone.api.Scores
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one notification: a decision the phone hasn't seen, while the app isn't on screen. */
class DecisionNoticesTest {
    @Test fun thePermissionCountsOnlyFromAndroid13() {
        // Android 10 to 12: no POST_NOTIFICATIONS permission exists, and it reads as denied; it mustn't block.
        for (sdk in 29..32) {
            assertTrue("sdk $sdk", DecisionNotices.allowed(sdk, notificationsOn = true, permissionGranted = false))
        }
        // Android 13 and later: it's needed.
        for (sdk in 33..37) {
            assertFalse("sdk $sdk", DecisionNotices.allowed(sdk, notificationsOn = true, permissionGranted = false))
            assertTrue("sdk $sdk", DecisionNotices.allowed(sdk, notificationsOn = true, permissionGranted = true))
        }
        // Notifications turned off for the app: never, on any version.
        for (sdk in 29..37) assertFalse(DecisionNotices.allowed(sdk, notificationsOn = false, permissionGranted = true))
    }

    private class Recorded : DecisionNotices.Out {
        val posted = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val updated = mutableListOf<String>()
        /** The notifications showing, as the system would list them. */
        val showing = linkedSetOf<String>()
        override fun post(d: Decision) {
            posted += d.id
            showing += d.id
        }
        override fun cancel(id: String) {
            cancelled += id
            showing -= id
        }
        override fun active(): Set<String> = showing.toSet()
        override fun update(d: Decision) {
            updated += "${d.id}:${d.count}"
        }
        override fun failed(d: Decision, why: String) {
            failed += "${d.id}: $why"
            showing += d.id
        }
    }

    private class Kept(var ids: List<String> = emptyList()) : DecisionNotices.Seen {
        override fun load() = ids
        override fun save(ids: List<String>) {
            this.ids = ids.toList()
        }
    }

    private fun d(id: String, state: String = "open", muted: Boolean = false, count: Int = 1) =
        Decision(id = id, title = "Allow $id?", state = state, muted = muted, count = count, options = listOf(DecisionOption("Allow once", pick = true), DecisionOption("No")))

    @Test fun aNewDecisionNotifiesOnceWhileTheAppIsAway() {
        val out = Recorded()
        val n = DecisionNotices({ true }, out, Kept())
        n.follow(listOf(d("d1")), background = true)
        // The same thing asked again: the same id with a higher count. A change, never a second alert.
        n.follow(listOf(d("d1", count = 3)), background = true)
        n.follow(listOf(d("d1", count = 3), d("d2")), background = true)
        assertEquals(listOf("d1", "d2"), out.posted)
    }

    /**
     * One notification per card id: a card that changes (its count, its
     * words, asked again with the same id) replaces its notification
     * silently, and never alerts again; a new id (or one back from hold) does.
     */
    @Test fun aChangedCardReplacesItsNotificationSilently() {
        val out = Recorded()
        val n = DecisionNotices({ true }, out, Kept())
        n.follow(listOf(d("d1")), background = true)
        n.follow(listOf(d("d1")), background = true)
        assertEquals("nothing changed: nothing posted again", emptyList<String>(), out.updated)
        n.follow(listOf(d("d1", count = 2)), background = true)
        val again = d("d1", count = 3).copy(again = dev.herdertower.phone.api.DecisionBack("Asked again: you answered “Allow once”", 9000))
        n.follow(listOf(again), background = true)
        n.follow(listOf(again.copy(title = "Allow d1 on prod?")), background = true)
        assertEquals(listOf("d1:2", "d1:3", "d1:3"), out.updated)
        assertEquals("it alerted once only", listOf("d1"), out.posted)
        // Swiped away: a change doesn't bring it back.
        out.cancel("d1")
        n.follow(listOf(again.copy(count = 4)), background = true)
        assertEquals(3, out.updated.size)
        // A new id alerts; so does one back from hold.
        n.follow(listOf(again.copy(count = 4), d("d2")), background = true)
        n.follow(listOf(d("d3").copy(back = dev.herdertower.phone.api.DecisionBack("PR #829 merged", 5000))), background = true)
        assertEquals(listOf("d1", "d2", "d3"), out.posted)
        // Asked again, in its line; and its answers as the card shows them, the pick first.
        assertEquals("Asked again: you answered “Allow once”", DecisionNotices.line(again))
        assertEquals("Nothing is blocked · asked 3×", DecisionNotices.line(d("d4", count = 3)))
        val late = Decision(id = "d5", kind = "choice", scores = Scores(risk = "low"), does = emptyList(), options = listOf(DecisionOption("A"), DecisionOption("B", pick = true), DecisionOption("C")))
        assertEquals(listOf(1 to "B", 0 to "A"), DecisionNotices.actions(late))
    }

    @Test fun nothingNotifiesOnScreenOrWithoutPermission() {
        val out = Recorded()
        val n = DecisionNotices({ true }, out, Kept())
        n.follow(listOf(d("d1")), background = false)
        // Seen in the app: going to the background later doesn't bring it up.
        n.follow(listOf(d("d1")), background = true)
        DecisionNotices({ false }, out, Kept()).follow(listOf(d("d2")), background = true)
        assertTrue(out.posted.isEmpty())
    }

    @Test fun aMutedSpacesDecisionIsSeenAndNeverNotified() {
        val out = Recorded()
        val kept = Kept()
        val n = DecisionNotices({ true }, out, kept)
        n.follow(listOf(d("d1", muted = true)), background = true)
        assertTrue(out.posted.isEmpty())
        assertEquals(listOf("d1"), kept.ids)
        // Its space unmuted: the same id, not new. Not then either, as on the Mac.
        n.follow(listOf(d("d1")), background = true)
        assertTrue(out.posted.isEmpty())
        // A decision being answered when first seen is remembered too.
        n.follow(listOf(d("d1"), d("d2", "answering")), background = true)
        n.follow(listOf(d("d1"), d("d2")), background = true)
        assertTrue(out.posted.isEmpty())
    }

    @Test fun anAnsweredOrGoneDecisionTakesItsNotificationAway() {
        val out = Recorded()
        val n = DecisionNotices({ true }, out, Kept())
        n.follow(listOf(d("d1"), d("d2"), d("d3")), background = true)
        // Answered on the Mac: its answer going in, nothing left to tap.
        n.follow(listOf(d("d1", "answering"), d("d2"), d("d3")), background = true)
        assertEquals(listOf("d1"), out.cancelled)
        // Its space muted: off the queue, and off the screen.
        n.follow(listOf(d("d2"), d("d3", muted = true)), background = true)
        assertEquals(setOf("d2"), out.showing)
        n.follow(emptyList(), background = true)
        assertTrue(out.showing.isEmpty())
        // An id is never new twice: the same need again later is another decision, with another id.
        n.follow(listOf(d("d2")), background = true)
        assertEquals(listOf("d1", "d2", "d3"), out.posted)
    }

    @Test fun whatWasSeenIsKeptAcrossRestarts() {
        val kept = Kept()
        val first = Recorded()
        DecisionNotices({ true }, first, kept).follow(listOf(d("d1")), background = true)
        assertEquals(listOf("d1"), kept.ids)
        // The process was stopped and started again in the background: no second alert for the same decision.
        val second = Recorded().apply { showing += "d1" }
        val n = DecisionNotices({ true }, second, kept)
        n.follow(listOf(d("d1"), d("d2")), background = true)
        assertEquals(listOf("d2"), second.posted)
        // Its notification from before the restart still goes when it's over.
        n.follow(listOf(d("d2")), background = true)
        assertEquals(listOf("d1"), second.cancelled)
        assertEquals(listOf("d1", "d2"), kept.ids)
    }

    @Test fun comingOnScreenClearsAndAnotherTowerStartsOver() {
        val out = Recorded()
        val kept = Kept()
        val n = DecisionNotices({ true }, out, kept)
        n.follow(listOf(d("d1")), background = true)
        n.clearAll()
        assertEquals(listOf("d1"), out.cancelled)
        n.forget()
        assertTrue(kept.ids.isEmpty())
        n.follow(listOf(d("d1")), background = true)
        assertEquals(listOf("d1", "d1"), out.posted)
    }

    @Test fun aFailedAnswerSaysSoOnTheNotification() {
        val out = Recorded()
        val n = DecisionNotices({ true }, out, Kept())
        n.failed(d("d1"), "the Mac didn't answer in time")
        assertEquals(listOf("d1: the Mac didn't answer in time"), out.failed)
        n.answered("d1")
        assertEquals(listOf("d1"), out.cancelled)
    }

    @Test fun theFirstTwoAnswersAreTheActions() {
        val three = Decision(id = "d", scores = Scores(risk = "low"), does = emptyList(), options = listOf(DecisionOption("B, magnified view", pick = true), DecisionOption("A"), DecisionOption("C")))
        assertEquals(listOf(0 to "B, magnified view", 1 to "A"), DecisionNotices.actions(three))
        assertEquals(emptyList<Pair<Int, String>>(), DecisionNotices.actions(Decision(id = "d")))
        // One that sends more than it says is read on its card first; one that has no button here changes nothing.
        fun sends(choice: Int) = three.copy(sends = listOf(dev.herdertower.phone.api.DecisionSends(choice = choice, text = "And tell the kitchen.")))
        assertEquals(emptyList<Pair<Int, String>>(), DecisionNotices.actions(sends(0)))
        assertEquals(emptyList<Pair<Int, String>>(), DecisionNotices.actions(sends(1)))
        assertEquals(2, DecisionNotices.actions(sends(2)).size)
        assertTrue("its buttons name the question they were put up with", DecisionNotices.face(three.copy(questionId = "q1")) != DecisionNotices.face(three.copy(questionId = "q2")))
        // A merge shows what merging would do first: only in the app.
        val merge = Decision(id = "m", kind = "merge", options = listOf(DecisionOption("#12 into dev")), prs = listOf(DecisionPr("o/app", 12, "dev", "pass")))
        assertEquals(emptyList<Pair<Int, String>>(), DecisionNotices.actions(merge))
        assertEquals("Production data · 3 sessions wait", DecisionNotices.line(Decision(why = "Production data", waiting = 3)))
        assertEquals("Nothing is blocked", DecisionNotices.line(Decision()))
        assertEquals("It deploys or releases", DecisionNotices.line(Decision(why = "it deploys or releases")))
    }

    /** What merges, deploys or deletes is answered from its card, wherever the card says it does. */
    @Test fun whatNeedsALookHasNoAnswersOnItsNotification() {
        fun q(title: String, vararg options: String, kind: String = "question") = Decision(id = "d", kind = kind, title = title, scores = Scores(risk = "low"), does = emptyList(), options = options.map { DecisionOption(it) })
        val look = listOf(
            q("Put the new shelf map on production now?", "Yes", "Not yet"),
            q("The checks pass. Go ahead?", "Merge #12 into dev", "Wait", kind = "choice"),
            q("Which one first?", "Deploy the map", "Write the guide"),
            q("Allow this?", "Allow once", "No", kind = "permission").copy(detail = "rm -rf build/old-labels"),
            q("Allow this?", "Allow once", "No", kind = "permission").copy(summary = "Clears out last year's labels.", full = "rm -rf labels/2025"),
            q("Go on?", "Yes", "No").copy(titleFull = "Go on, and then publish the price list?"),
            q("Take the bigger printer?", "Yes", "No").copy(options = listOf(DecisionOption("Yes", why = "It is charged by the month"), DecisionOption("No"))),
            q("Which printer?", "Small", "Big").copy(scores = Scores(risk = "high")),
            q("Alte Etiketten löschen?", "Ja", "Nein"),
            // No score: nothing says what it can do ("Roll it out to everyone?").
            q("Which printer?", "Small", "Big").copy(scores = null),
            q("Which printer?", "Small", "Big").copy(scores = Scores()),
            q("Which printer?", "Small", "Big").copy(scores = Scores(risk = "medium", riskWhy = "it can be changed later")),
            // A tower from before `does`: nothing says what it can do.
            q("Which printer?", "Small", "Big").copy(does = null),
            // The tower says what it does, also in a word this app doesn't know.
            q("Which printer?", "Small", "Big").copy(does = listOf("spend")),
            q("Which printer?", "Small", "Big").copy(does = listOf("emails")),
            // One answer for several questions, and the words of only one of them.
            q("Which colour for the shelf labels? (and 1 more)", "Green · Yes", "Blue · No"),
            q("Which colour? (and 1 more; 1 answered in the terminal)", "Green · Yes", "Blue · No"),
            q("Which colour? (2 answered in the terminal)", "Green · Yes", "Blue · No"),
            // The same button twice.
            q("Where?", "Keep the map as a page of its own behind a switch", "Keep the map as a page of its own behind a menu"),
        )
        for (d in look) assertEquals(d.toString(), emptyList<Pair<Int, String>>(), DecisionNotices.actions(d))
        val fine = listOf(
            q("Which colour for the shelf labels?", "Green", "Blue"),
            q("Should the map open on the first shelf or the last one seen?", "The first", "The last one seen", kind = "choice"),
            q("Allow this?", "Allow once", "No", kind = "permission").copy(detail = "npm test"),
            q("Which printer?", "Small", "Big"),
            // Why it came to the user is no word on what it does: a rule says this of a question that only reads.
            q("How many old labels are there?", "Count them", "Skip it").copy(why = "it deploys or releases"),
        )
        for (d in fine) assertEquals(d.toString(), 2, DecisionNotices.actions(d).size)
    }

    /** The question once, what it's about, then why it waits. */
    @Test fun aNotificationSaysTheQuestionOnceAndWhatItIsAbout() {
        val long = Decision(id = "d", kind = "question", title = "Should the map open on the first shelf or the last one seen?", why = "design", waiting = 1, summary = "People come back to the map several times a visit.")
        assertEquals("People come back to the map several times a visit.", DecisionNotices.brief(long))
        assertEquals("Needs your answer", DecisionNotices.bigTitle(long))
        assertEquals("${long.title}\n${long.summary}\nDesign · 1 session waits", DecisionNotices.bigText(long))
        // A command: what it does, and the command itself.
        val bash = Decision(id = "d", kind = "permission", title = "Allow this?", detail = "npm test\nnpm run lint")
        assertEquals("npm test", DecisionNotices.brief(bash))
        assertEquals("Allow this?", DecisionNotices.bigTitle(bash))
        assertEquals("Runs the tests.\nnpm test\nnpm run lint\nNothing is blocked", DecisionNotices.bigText(bash.copy(summary = "Runs the tests.")))
        assertTrue(DecisionNotices.bigText(bash, "Couldn't answer: the question changed.").startsWith("Couldn't answer: the question changed.\n"))
        // Neither: as before.
        assertEquals("Design · 1 session waits", DecisionNotices.brief(long.copy(summary = "")))
        // The tower's summary comes a moment after the card: the notification is replaced.
        assertFalse(DecisionNotices.face(long) == DecisionNotices.face(long.copy(summary = "")))
    }

    /** An answer is found by its words: another one in its place is never sent for it. */
    @Test fun anAnswerIsFoundByItsWords() {
        fun d(vararg labels: String) = Decision(id = "d", scores = Scores(risk = "low"), does = emptyList(), options = labels.map { DecisionOption(it) })
        val find = { d: Decision, l: String -> dev.herdertower.phone.api.DecisionsApi.optionNamed(d, l) }
        assertEquals(1, find(d("Blue", "Green"), "Green"))
        assertEquals(null, find(d("Blue", "Red"), "Green"))
        // Two that begin alike: told apart by all their words, and by a shorter label from an older version not at all.
        val a = "Keep the map as a page of its own behind a switch"
        val b = "Keep the map as a page of its own behind a menu"
        assertEquals(1, find(d(a, b), b))
        assertEquals(null, find(d(a, b), a.take(40)))
        assertEquals(0, find(d(a, "No"), a.take(40)))
    }

    /** What is cut off can be the "but keep the backup": who can't read an answer to its end isn't offered it, nor the other one alone. */
    @Test fun anAnswerThatCanNotBeReadWholeIsNotOffered() {
        fun d(vararg labels: String) = Decision(id = "d", scores = Scores(risk = "low"), does = emptyList(), options = labels.map { DecisionOption(it) })
        fun long(n: Int) = "Take the long bed for the beans and leave the round one as it is until the frost is over".padEnd(n, '!').take(n)
        assertEquals(listOf(long(40), "No"), DecisionNotices.actions(d(long(40), "No")).map { it.second })
        for (n in listOf(41, 90)) {
            assertEquals("$n letters", emptyList<Pair<Int, String>>(), DecisionNotices.actions(d(long(n), "No")))
            assertEquals("the second one", emptyList<Pair<Int, String>>(), DecisionNotices.actions(d("No", long(n))))
            assertEquals("alone", emptyList<Pair<Int, String>>(), DecisionNotices.actions(d(long(n))))
        }
        // Short enough, and too wide for this phone's row all the same.
        val asked = mutableListOf<List<String>>()
        assertEquals(emptyList<Pair<Int, String>>(), DecisionNotices.actions(d(long(40), "No")) { asked += it; false })
        assertEquals("both together", listOf(listOf(long(40), "No")), asked)
        // The third is on the card only, as ever.
        assertEquals(2, DecisionNotices.actions(d("Yes", "No", long(90))).size)
    }

    /** Widths as measured on Android 15: "No", "Open", and an answer of 25, 40 letters. */
    @Test fun aRowOfButtonsFitsOrIsCut() {
        val (no, open) = 18f to 32f
        assertTrue(DecisionNotices.rowFits(listOf(155f, no, open), 411f))
        assertFalse(DecisionNotices.rowFits(listOf(250f, no, open), 411f))
        assertFalse("a small phone", DecisionNotices.rowFits(listOf(155f, no, open), 320f))
        assertTrue("a tablet", DecisionNotices.rowFits(listOf(250f, no, open), 600f))
        assertTrue(DecisionNotices.rowFits(listOf(30f, no, open), 320f))
    }

    /** Rule 5: a decision back from hold notifies once, as a new one, with why; one on hold never does. */
    @Test fun aDecisionBackFromHoldNotifiesOnceAndOneOnHoldNever() {
        val out = Recorded()
        val kept = Kept()
        val n = DecisionNotices({ true }, out, kept)
        n.follow(listOf(d("d1")), background = true)
        // Held: it leaves the list; never notified while held.
        n.follow(emptyList(), background = true)
        n.follow(listOf(d("d2").copy(hold = dev.herdertower.phone.api.DecisionHold("later"))), background = true)
        assertEquals(listOf("d1"), out.posted)
        // Back, saying why: once. Seen again with the same back: nothing.
        val back = d("d1").copy(back = dev.herdertower.phone.api.DecisionBack("PR #829 merged, which it waited for", 5000))
        n.follow(listOf(back), background = true)
        n.follow(listOf(back), background = true)
        assertEquals(listOf("d1", "d1"), out.posted)
        assertEquals("Back from hold: PR #829 merged, which it waited for", DecisionNotices.line(back))
        val lost = dev.herdertower.phone.api.DecisionBack("Your answer didn't reach the session: it was busy.", 5)
        assertEquals("it never was on hold", "Your answer didn't reach the session: it was busy", DecisionNotices.line(back.copy(again = lost, back = lost)))
        // After a restart the mark is still there; back once more (later) notifies again.
        val again = DecisionNotices({ true }, out, kept)
        again.follow(listOf(back), background = true)
        again.follow(listOf(d("d1").copy(back = dev.herdertower.phone.api.DecisionBack("PR #830 has new commits", 9000))), background = true)
        assertEquals(listOf("d1", "d1", "d1"), out.posted)
    }

    /** Let go from hold on this phone: no notification for it here. */
    @Test fun oneLetGoHereDoesNotNotify() {
        val out = Recorded()
        val n = DecisionNotices({ true }, out, Kept())
        val back = d("d1").copy(back = dev.herdertower.phone.api.DecisionBack("you let it go from hold", 7000))
        n.seenBack(back)
        n.follow(listOf(back), background = true)
        assertEquals(emptyList<String>(), out.posted)
    }

    /** Who asked something on a card hears the answer once: from its own notification, which is only read. */
    @Test fun theAnswerToTheUsersQuestionIsNewsOnce() {
        val out = Recorded()
        val kept = Kept()
        val n = DecisionNotices({ true }, out, kept)
        fun card(vararg a: AskedBack, at: Long) = d("d1").copy(does = emptyList(), scores = Scores(risk = "low"), askedBack = a.toList(), again = DecisionBack("line", at))
        val asked = AskedBack(1, "is it tested?", 10)
        val told = asked.copy(answer = "Yes, on two phones.", by = "the tower", answeredMs = 20)
        n.follow(listOf(d("d1")), background = false)
        n.follow(listOf(card(asked, at = 10)), background = true)
        assertEquals("the question going out isn't news", emptyList<String>(), out.posted)
        n.follow(listOf(card(told, at = 20)), background = true)
        n.follow(listOf(card(told, at = 20)), background = true)
        assertEquals("once", listOf("d1"), out.posted)
        // Read and swiped away; the app was stopped and started since.
        out.cancel("d1")
        DecisionNotices({ true }, out, kept).follow(listOf(card(told, at = 20)), background = true)
        assertEquals(listOf("d1"), out.posted)
        // A better answer to the same question, and one to another question.
        n.follow(listOf(card(told.copy(answer = "On three.", answeredMs = 30), at = 30)), background = true)
        val both = card(told.copy(answer = "On three.", answeredMs = 30), AskedBack(2, "who made it?", 25, "Anna.", "shop", 40), at = 40)
        n.follow(listOf(both), background = true)
        assertEquals(listOf("d1", "d1", "d1"), out.posted)

        assertFalse("swiping it away leaves the card", DecisionNotices.swipeDismisses(both))
        assertTrue("no answers in it: they read first", DecisionNotices.actions(both).isEmpty())
        assertTrue("another card's is as ever", DecisionNotices.swipeDismisses(d("d1")) && DecisionNotices.actions(card(at = 0).copy(again = null)).isNotEmpty())
        assertEquals("You asked: who made it?" to "Shop: Anna.", both.news!!.let { DecisionNotices.asked(it) to DecisionNotices.says(it) })
        assertEquals("You asked: who made it?\nShop: Anna.\n\nYou asked: is it tested?\nThe tower: On three.\n\nAllow d1?", DecisionNotices.newsText(both))
    }

    @Test fun anAnswerOnAMutedOrHeldCardIsNoNews() {
        val out = Recorded()
        val n = DecisionNotices({ true }, out, Kept())
        val told = d("d1").copy(askedBack = listOf(AskedBack(1, "is it tested?", 10, "Yes.", "the tower", 20)), again = DecisionBack("line", 20))
        n.follow(listOf(d("d1"), d("d2")), background = false)
        n.follow(listOf(told.copy(muted = true), told.copy(id = "d2", hold = dev.herdertower.phone.api.DecisionHold("later"))), background = true)
        assertEquals(emptyList<String>(), out.posted)
        n.follow(listOf(told, told.copy(id = "d2")), background = true)
        assertEquals("nor when it comes back: it was there to read", emptyList<String>(), out.posted)
        // Seen on the screen: no notification for it later.
        val other = told.copy(id = "d3")
        n.follow(listOf(other), background = false)
        n.follow(listOf(other), background = true)
        assertEquals(emptyList<String>(), out.posted)
    }
}
