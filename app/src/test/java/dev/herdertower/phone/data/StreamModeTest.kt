package dev.herdertower.phone.data

import dev.herdertower.phone.data.TowerSession.StreamMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamModeTest {
    @Test fun theVoiceStreamDoesNotFollowTheScreen() {
        // The phone is the voice: on screen or not, lingering or not, it's the same stream (no reconnect).
        for (fg in listOf(true, false)) for (linger in listOf(true, false)) {
            assertEquals(StreamMode.Voice, TowerSession.streamMode(voice = true, foreground = fg, lingering = linger))
        }
    }

    @Test fun thePanelFeedOnlyWhileOnScreenOrWaitingForAReply() {
        assertEquals(StreamMode.Panel, TowerSession.streamMode(voice = false, foreground = true, lingering = false))
        assertEquals(StreamMode.Panel, TowerSession.streamMode(voice = false, foreground = false, lingering = true))
        assertEquals(StreamMode.Idle, TowerSession.streamMode(voice = false, foreground = false, lingering = false))
    }

    /** What a drop does: off screen the panel's feed stops (no retrying while away); on screen a stream live a while reopens at once. */
    @Test fun aDropOffScreenStopsAndALiveOneReopensAtOnce() {
        val drop = TowerSession::afterDrop
        // Off screen, held only because the app just left: stop, whatever it was.
        assertEquals(TowerSession.Drop.StopInBackground, drop(false, false, false, 60_000L, TowerSession.MIN_LIVE_MS))
        assertEquals(TowerSession.Drop.StopInBackground, drop(false, false, false, null, TowerSession.MIN_LIVE_MS))
        // The voice, or a reply awaited, keeps trying off screen: it reopens at once when it had been live a while.
        assertEquals(TowerSession.Drop.AtOnce, drop(true, false, false, 60_000L, TowerSession.MIN_LIVE_MS))
        assertEquals(TowerSession.Drop.AtOnce, drop(false, false, true, 60_000L, TowerSession.MIN_LIVE_MS))
        // On screen: live a while, at once; never got through, or dropped right after hello, the backoff (no tight loop).
        assertEquals(TowerSession.Drop.AtOnce, drop(false, true, false, TowerSession.MIN_LIVE_MS, TowerSession.MIN_LIVE_MS))
        assertEquals(TowerSession.Drop.Backoff, drop(false, true, false, TowerSession.MIN_LIVE_MS - 1, TowerSession.MIN_LIVE_MS))
        assertEquals(TowerSession.Drop.Backoff, drop(false, true, false, null, TowerSession.MIN_LIVE_MS))
    }

    /** The connection service runs while paired and wanted: not as the voice (its own), not offline, not once the pairing broke. */
    @Test fun theConnectionServiceRunsOnlyWhenItHoldsSomething() {
        val live = Link.Live(false)
        assertEquals(true, LinkService.wanted(paired = true, voice = false, offline = false, stayConnected = true, link = live))
        // Between tries, or idle in the background: still wanted (that's what it's for).
        assertEquals(true, LinkService.wanted(true, false, false, true, Link.Retrying(5, "x", 2)))
        assertEquals(true, LinkService.wanted(true, false, false, true, Link.Idle))
        assertEquals("turned off", false, LinkService.wanted(true, false, false, false, live))
        assertEquals("the voice holds it", false, LinkService.wanted(true, true, false, true, Link.Live(true)))
        assertEquals("the Mac offline: nothing to hold", false, LinkService.wanted(true, false, true, true, Link.Offline("x", 1)))
        assertEquals("not paired", false, LinkService.wanted(false, false, false, true, Link.Unpaired))
        assertEquals(false, LinkService.wanted(true, false, false, true, Link.Revoked("no")))
        assertEquals(false, LinkService.wanted(true, false, false, true, Link.CertificateChanged("ab")))
        assertEquals("Tower · Test Mac", LinkService.title(" Test Mac "))
        assertEquals("Tower", LinkService.title(""))
    }

    /** Held by the connection service, a drop off screen retries (the process may use the network) instead of stopping. */
    @Test fun aHeldStreamRetriesOffScreen() {
        // The session passes "lingering or held" as lingering.
        assertEquals(TowerSession.Drop.AtOnce, TowerSession.afterDrop(false, false, true, 60_000L))
        assertEquals(TowerSession.Drop.Backoff, TowerSession.afterDrop(false, false, true, null))
    }

    /** The keep and the checks fit the tower's pings (every 10 s) and its stuck-stream limit (30 s). */
    @Test fun theTimingsFitTheTowersPings() {
        assertTrue("a healthy stream pings within the silence allowed", TowerSession.STALE_MS > 10_000)
        assertTrue("a dead one is found before the read timeout (22 s)", TowerSession.STALE_MS < 22_000)
        assertTrue("a few minutes away keeps the stream", TowerSession.BACKGROUND_KEEP_MS >= 3 * 60_000)
        assertTrue("the check waits less than the grace", TowerSession.RESUME_CHECK_MS < TowerSession.RESUME_GRACE_MS)
    }

    /** The Mac off: the phone stops trying after the window, never before its tries, and a brief drop never gets there. */
    @Test fun thePhoneGivesUpOnlyAfterTheWindowAndItsTries() {
        val t0 = 1_000_000L
        // A brief drop: a few seconds of failures, nowhere near the window.
        assertEquals(false, TowerSession.givesUp(t0, attempts = 3, now = t0 + 8_000))
        // Two minutes of failures with its tries: it stops.
        assertEquals(true, TowerSession.givesUp(t0, attempts = 14, now = t0 + TowerSession.GIVE_UP_MS))
        assertEquals(false, TowerSession.givesUp(t0, attempts = 14, now = t0 + TowerSession.GIVE_UP_MS - 1))
        // A phone asleep through the window: not before its tries.
        assertEquals(false, TowerSession.givesUp(t0, attempts = 2, now = t0 + 10 * TowerSession.GIVE_UP_MS))
        assertEquals(true, TowerSession.givesUp(t0, attempts = TowerSession.GIVE_UP_TRIES, now = t0 + 10 * TowerSession.GIVE_UP_MS))
        // The backoff up to the window: 1, 2, 5, then every 10 s; about a dozen tries in two minutes.
        var t = 0L
        var n = 0
        while (!TowerSession.givesUp(0, n, t)) {
            t += 1000L * TowerSession.BACKOFF[minOf(n, TowerSession.BACKOFF.lastIndex)]
            n++
        }
        assertEquals(true, n in 12..15)
    }

    /** The calm card: no countdown, Connect, and since when (a Mac off for days says its day). */
    @Test fun offlineIsACalmCardWithConnect() {
        val n = dev.herdertower.phone.ui.LinkModel.connectionNotice(Link.Offline("Can't reach the Mac.", 5))!!
        assertEquals(dev.herdertower.phone.ui.NoticeAction.Connect, n.action)
        assertEquals(
            "The Mac is offline. The phone stopped trying (no answer since Sat 18:05), so it doesn't wake or drain the battery; it tries again when you open the app, or tap Connect.",
            dev.herdertower.phone.ui.LinkModel.offlineWords(Link.Offline("x", 5)) { "Sat 18:05" },
        )
    }
}
