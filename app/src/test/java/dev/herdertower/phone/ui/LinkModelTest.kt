package dev.herdertower.phone.ui

import dev.herdertower.phone.api.AudioClip
import dev.herdertower.phone.data.Link
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkModelTest {
    @Test fun theOrbPlaysWhatThePhoneDoesOverTheTowersPhase() {
        assertEquals("listening", LinkModel.orbPhase(true, "idle", recording = true, sending = false, playing = null))
        assertEquals("transcribing", LinkModel.orbPhase(true, "idle", false, true, null))
        assertEquals("speaking", LinkModel.orbPhase(true, "thinking", false, false, AudioClip(kind = "reply")))
        assertEquals("announcing", LinkModel.orbPhase(true, "idle", false, false, AudioClip(kind = "alert")))
        assertEquals("off", LinkModel.orbPhase(false, "idle", false, false, null))
        assertEquals("blocked", LinkModel.orbPhase(true, "blocked", false, false, null))
    }

    @Test fun aRetryInFlightKeepsTheSameCard() {
        val reason = "Can't reach the tower."
        // Away: fail, retry, fail again. The card must not drop out while the retry is in flight.
        val seq = listOf<Link>(Link.Connecting(0), Link.Retrying(1, reason, 1), Link.Connecting(1, reason), Link.Retrying(2, reason, 2), Link.Connecting(2, reason))
        val shown = seq.map { LinkModel.connectionNotice(it) }
        assertNull(shown[0]) // a first try says nothing yet
        assertTrue(shown.drop(1).all { it?.action == NoticeAction.Retry && it.message.startsWith(reason) })
        assertEquals("$reason Trying again in 2 s.", shown[3]!!.message)
        assertEquals("$reason Trying again now.", shown[4]!!.message)
        assertNull(LinkModel.connectionNotice(Link.Live(false)))
        assertEquals(NoticeAction.Repair, LinkModel.connectionNotice(Link.Revoked("gone"))!!.action)
        // Nothing of the tower's answers on this network: the card also opens the scanner.
        val here = LinkModel.connectionNotice(Link.Retrying(10, dev.herdertower.phone.data.RouteWords.OTHER_NETWORK, 3))!!
        assertEquals(true, here.scan)
        assertEquals(false, LinkModel.connectionNotice(Link.Retrying(10, "The tower closed the connection.", 1))!!.scan)
    }

    @Test fun anOldQueueIsOneLineWithTheTimeItWasRead() {
        val at = { _: Long -> "02:10" }
        val off = dev.herdertower.phone.data.RouteWords.NO_NETWORK
        assertEquals("nothing to pair", false, LinkModel.connectionNotice(Link.Retrying(5, off, 2))!!.scan)
        fun line(l: Link, readAt: Long = 5) = LinkModel.line(l, readAt, current = false, clock = at)
        assertNull("all is well", LinkModel.line(Link.Live(false), 5, current = true, clock = at))
        // The first try, back from the pocket, given up: what shows is old in all of them.
        listOf(Link.Connecting(0), Link.Connecting(1, "No answer."), Link.Idle, Link.Live(false, resuming = true), Link.Retrying(5, "No answer.", 2)).forEach {
            assertEquals("$it", "Not connected. As of 02:10", line(it))
        }
        assertEquals("This phone has no network. As of 02:10", line(Link.Retrying(5, off, 2)))
        assertEquals("never read", "Not connected.", line(Link.Retrying(5, "No answer.", 2), readAt = 0))
        assertEquals("connected, and the queue still not read", "Waiting for the tower. As of 02:10", line(Link.Live(false)))
        assertEquals("This phone has to be paired again. As of 02:10", line(Link.Revoked("gone")))
    }

    /** Answers are taken only from a queue of now ([dev.herdertower.phone.data.TowerSession.current]), and only an old one has the line: they never stand there together. */
    @Test fun theLineStandsOnlyWhileNothingCanBeAnswered() {
        val links = listOf(
            Link.Idle, Link.Connecting(0), Link.Connecting(1, "No answer."), Link.Live(false), Link.Live(false, resuming = true), Link.Retrying(5, "No answer.", 2),
            Link.Offline("No answer.", 5), Link.Revoked("gone"), Link.CertificateChanged("other"),
        )
        for (l in links) {
            assertNull("$l", LinkModel.line(l, 5, current = true))
            assertTrue("$l", LinkModel.line(l, 5, current = false) != null)
        }
    }
}
