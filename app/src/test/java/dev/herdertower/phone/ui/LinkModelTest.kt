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

    @Test fun aLostConnectionIsOneLineWithTheTimeOfWhatIsShown() {
        val at = { _: Long -> "02:10" }
        assertNull("all is well", LinkModel.line(Link.Live(false), 5, at))
        assertNull("a first try isn't a loss", LinkModel.line(Link.Connecting(0), 0, at))
        // Trying, waiting to try and given up read the same: the line doesn't blink.
        listOf(Link.Connecting(2, "No answer."), Link.Retrying(5, "No answer.", 2), Link.Offline("No answer.", 1)).forEach {
            assertEquals("Can't reach the Mac. Showing 02:10", LinkModel.line(it, 5, at))
        }
        val off = dev.herdertower.phone.data.RouteWords.NO_NETWORK
        assertEquals("This phone has no network. Showing 02:10", LinkModel.line(Link.Retrying(5, off, 2), 5, at))
        assertEquals("nothing to pair", false, LinkModel.connectionNotice(Link.Retrying(5, off, 2))!!.scan)
        assertEquals("nothing was seen yet", "Can't reach the Mac.", LinkModel.line(Link.Retrying(5, "No answer.", 2), 0, at))
        assertEquals("This phone has to be paired again. Showing 02:10", LinkModel.line(Link.Revoked("gone"), 5, at))
    }
}
