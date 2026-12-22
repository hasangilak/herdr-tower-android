package dev.herdertower.phone.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** A press counts only for the answer that was under the finger when it came down, once that had stood still. */
class StillTest {
    private var now = 10_000L
    private val stage = Stage()
    private fun answer(card: String = "a", says: String = "Yes", y: Int = 1_000) = Still(stage) { now }.apply { shows(card, says, true); stands(50, y, 120, 120) }
    private fun Still.tapped(after: Long = 60): Press { down(); now += after; lifted(); return press() }
    private fun not(why: NotSent) = Press.Not(why)

    @Test fun theNextCardTakesNoPressUntilItHasStoodStill() {
        val s = answer()
        now += STILL_MS - 1
        assertEquals(not(NotSent.Came), s.tapped(after = 0))
        now += 1
        assertEquals("the time is the one when the finger came down", Press.Counts(STILL_MS), s.tapped(after = 400))
    }

    /** "Close it", and in its place "Close anyway" as soon as the tower has answered: two taps in a row are for the first. The same for "Undo anyway" and "Stop merging". */
    @Test fun theSecondOfTwoTapsIsNotForTheButtonThatCameUpUnderIt() {
        for (gap in listOf(60L, 250, 600)) {
            val first = answer(card = "close", says = "Close it")
            now += 5_000
            assertEquals(true, first.tapped() is Press.Counts)
            now += 20
            stage.cleared(now) // its dialog closed, the next one opens in the same place
            val second = answer(card = "busy", says = "Close anyway")
            now += gap
            assertEquals("$gap ms later", not(NotSent.Came), second.tapped())
            now += STILL_MS
            assertEquals("read, and pressed again", true, second.tapped() is Press.Counts)
        }
    }

    @Test fun aFingerThatWasDownTooEarlyDoesNotCountByWaiting() {
        val s = answer()
        now += 300
        assertEquals(not(NotSent.Came), s.tapped(after = 2_000))
    }

    @Test fun whateverMovesItStartsTheTimeAgain() {
        val s = answer()
        now += 5_000
        s.stands(50, 1_290, 120, 120) // a reply came in above it
        now += 200
        assertEquals(not(NotSent.Moved), s.tapped())
        now += STILL_MS
        assertEquals(true, s.tapped() is Press.Counts)
    }

    @Test fun movedBetweenDownAndUpSendsNothing() {
        val s = answer()
        now += 5_000
        s.down()
        now += 100
        s.stands(50, 1_100, 120, 120)
        now += 100
        s.lifted()
        assertEquals(not(NotSent.Moved), s.press())
    }

    @Test fun anotherCardOrOtherWordsInTheSamePlaceAreAnotherAnswer() {
        val s = answer()
        now += 5_000
        s.shows("b", "Yes", true)
        now += 100
        assertEquals("the same word on another card", not(NotSent.Changed), s.tapped())
        now += 5_000
        s.down()
        s.shows("b", "No", true)
        s.lifted()
        assertEquals(not(NotSent.Changed), s.press())
    }

    @Test fun whatStaysAsItIsKeepsItsTime() {
        val s = answer()
        repeat(20) { now += 100; s.shows("a", "Yes", true); s.stands(51, 1_002, 120, 120) } // the clock's text, a rounding
        assertEquals(Press.Counts(2_000), s.tapped())
    }

    @Test fun aCardThatIsStillFindingItsPlaceOnlyJustCameUp() {
        val s = answer()
        now += 200
        s.stands(50, 1_080, 120, 120)
        now += 600
        assertEquals("the time starts with its last move", not(NotSent.Came), s.tapped())
    }

    @Test fun smallStepsAddUpToAMove() {
        val s = answer()
        now += 5_000
        for (i in 1..4) { now += 16; s.stands(50, 1_000 + 2 * i, 120, 120) }
        assertEquals(not(NotSent.Moved), s.tapped())
    }

    @Test fun theUsersOwnScrollIsNoMove() {
        val s = answer(y = 2_600)
        now += 3_000
        for (y in 2_500 downTo 1_600 step 100) { stage.scrolled(-100f, now); s.stands(50, y, 120, 120); now += 16 }
        assertEquals(true, s.tapped() is Press.Counts)
        // What comes in above it after that is one.
        now += 200
        s.stands(50, 1_900, 120, 120)
        assertEquals(not(NotSent.Moved), s.tapped())
    }

    @Test fun aSlowScrollIsNoMoveEither() {
        for (step in listOf(1.4f, 2.9f, 3.4f, 6.5f)) {
            val s = answer(y = 2_000)
            now += 3_000
            var y = 2_000f
            // The list is laid out some milliseconds after the scroll is told.
            repeat(30) { stage.scrolled(-step, now); y -= step; now += 4; s.stands(50, Math.round(y), 120, 120); now += 12 }
            now += 200
            assertEquals("$step px a frame", true, s.tapped() is Press.Counts)
        }
    }

    @Test fun aReplyThatComesInDuringAScrollIsAMove() {
        val s = answer(y = 2_000)
        now += 3_000
        stage.scrolled(-40f, now)
        s.stands(50, 1_960, 120, 120)
        now += 16
        stage.scrolled(-40f, now)
        s.stands(50, 2_210, 120, 120) // 40 up by the finger, 290 down by the reply
        now += 100
        assertEquals(not(NotSent.Moved), s.tapped())
        now += STILL_MS
        // The other way than the finger goes: not by it either.
        stage.scrolled(-300f, now)
        s.stands(50, 2_260, 120, 120)
        assertEquals(not(NotSent.Moved), s.tapped())
    }

    @Test fun aListAtItsEndMovesLessThanTheFinger() {
        val s = answer()
        now += 3_000
        stage.scrolled(-200f, now)
        s.stands(50, 930, 120, 120)
        assertEquals(true, s.tapped() is Press.Counts)
    }

    @Test fun halfOfItMustBeInView() {
        val s = answer()
        now += 5_000
        s.stands(50, 1_000, 120, 59)
        assertEquals(not(NotSent.Cut), s.tapped())
        s.stands(50, 1_000, 120, 60)
        assertEquals(true, s.tapped() is Press.Counts)
    }

    @Test fun aTallAnswerCountsOnceAFingerFindsRoomOnIt() {
        val s = Still(stage, finger = 96) { now }.apply { shows("a", "Yes", true); stands(50, 1_000, 400, 95) }
        now += 5_000
        assertEquals(not(NotSent.Cut), s.tapped())
        s.stands(50, 1_000, 400, 96)
        assertEquals(true, s.tapped() is Press.Counts)
    }

    @Test fun aMenuThatClosedOrTheAppThatCameBackStartsItAgain() {
        val s = answer()
        now += 5_000
        stage.cleared(now)
        now += 300
        assertEquals(not(NotSent.Came), s.tapped())
        now += STILL_MS
        assertEquals(true, s.tapped() is Press.Counts)
    }

    @Test fun answersThatCanBeTappedAgainAreLikeNewOnes() {
        val s = answer()
        now += 5_000
        s.shows("a", "Yes", false)
        now += 5_000
        s.shows("a", "Yes", true)
        now += 100
        assertEquals(not(NotSent.Came), s.tapped())
    }

    /**
     * The line of a lost connection takes its room at the top. On a small phone the open card goes 49 dp down with it and up
     * again when it goes: then the second answer stands where a finger aims at the first. While the line is there no answer
     * can be tapped ([LinkModelTest]); this is a press after it, whichever the screen shows first, the move or the answers
     * that can be tapped again, and at any moment.
     */
    @Test fun whenTheLineOfALostConnectionGoesNoPressIsForTheAnswerThatCameUnderTheFinger() {
        for (moveFirst in listOf(true, false)) for (gap in listOf(0L, 16, 100)) {
            val first = answer(says = "First", y = 1_098)
            val second = answer(says = "Second", y = 1_210)
            listOf(first, second).forEach { it.shows("a", if (it === first) "First" else "Second", false) }
            now += 5_000
            // A finger is down on the first one's middle, 1158, when the line goes; that is the second one's place from now on.
            first.down()
            val move = { first.stands(50, 1_000, 120, 120); second.stands(50, 1_112, 120, 120) }
            val on = { first.shows("a", "First", true); second.shows("a", "Second", true) }
            if (moveFirst) move() else on()
            now += gap
            if (moveFirst) on() else move()
            val gone = now
            first.lifted()
            assertEquals("down before, up after", true, first.press() is Press.Not)
            for (ms in 0 until STILL_MS step 10) {
                now = gone + ms
                assertEquals("$ms ms after it went", true, second.tapped() is Press.Not)
            }
            now = gone + STILL_MS
            assertEquals("it has stood there for that long: it is the one they see", true, second.tapped() is Press.Counts)
        }
    }

    @Test fun theTowersOwnNotSentIsSaidOnce() {
        assertEquals("Not sent: the card had only just come up. Please look and tap again.", DecisionModel.notIn(NotSent.Came.words))
        assertEquals("It didn't go in: the dialog moved on", DecisionModel.notIn("the dialog moved on"))
        assertEquals("Couldn't answer: no such question", DecisionModel.said("Couldn't answer", "no such question"))
    }

    @Test fun aPressWithoutAFingerCountsFromItsOwnMoment() {
        val s = answer()
        now += 100
        assertEquals("TalkBack, a keyboard", not(NotSent.Came), s.press())
        now += 900
        assertEquals(Press.Counts(1_000), s.press())
        // A finger that slid off long ago is not this press.
        s.down(); s.lifted()
        now += 1_000
        assertEquals(Press.Counts(2_000), s.press())
    }

    /** The text of a card scrolls and the answers stand below it: when they move then, the scroll didn't do it. */
    @Test fun aTextThatScrollsAboveTheAnswersExcusesNothing() {
        val s = answer()
        now += 5_000
        repeat(3) { stage.scrolled(-80f, now); stage.took(-80f, text = -80f); now += 16 }
        s.stands(50, 853, 120, 120)
        now += 200
        assertEquals(not(NotSent.Moved), s.tapped())
    }

    /** At the top of the list the finger pulls on, and a reply comes in above. */
    @Test fun whatNoListTookExcusesNothing() {
        val s = answer()
        now += 5_000
        repeat(3) { stage.scrolled(80f, now); stage.took(0f, text = 0f); now += 16 }
        s.stands(50, 1_147, 120, 120)
        now += 200
        assertEquals(not(NotSent.Moved), s.tapped())
    }

    /** A list that is laid out while it takes the step, before it has said how much. */
    @Test fun eachStepExcusesOnce() {
        val s = answer()
        now += 5_000
        stage.scrolled(-80f, now)
        s.stands(50, 920, 120, 120)
        stage.took(-80f, text = 0f)
        now += 5
        s.stands(50, 840, 120, 120)
        now += 200
        assertEquals(not(NotSent.Moved), s.tapped())
    }

    /** An answer in the text itself (what a PR's session can do) goes along with it. */
    @Test fun anAnswerInTheTextGoesAlongWithIt() {
        val s = Still(stage, inText = true) { now }.apply { shows("a", "Resolve", true); stands(50, 1_000, 120, 120) }
        now += 5_000
        for (y in 960 downTo 600 step 40) { stage.scrolled(-40f, now); stage.took(-40f, text = -40f); now += 4; s.stands(50, y, 120, 120); now += 12 }
        now += 100
        assertEquals(true, s.tapped() is Press.Counts)
    }
}
