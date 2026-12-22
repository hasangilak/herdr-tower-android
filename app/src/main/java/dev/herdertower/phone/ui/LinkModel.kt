package dev.herdertower.phone.ui

import dev.herdertower.phone.api.AudioClip
import dev.herdertower.phone.data.Link

enum class NoticeAction { Retry, Repair, Connect }

/** The connection card's words and its button. */
data class ConnectionNoticeUi(
    val message: String,
    val action: NoticeAction,
    /** Nothing of the tower's answers on this network: the card also opens the scanner, to pair again here. */
    val scan: Boolean = false,
)

/** How the phone stands with the Mac, in words, and what the orb plays. */
object LinkModel {
    /**
     * The phase the orb plays, as on the Mac, with what the phone itself is
     * doing on top: recording is listening, sending is transcribing, a clip
     * playing is speaking (an alert or its bell: announcing).
     */
    fun orbPhase(connected: Boolean, towerPhase: String?, recording: Boolean, sending: Boolean, playing: AudioClip?): String = when {
        recording -> "listening"
        sending -> "transcribing"
        playing != null -> if (playing.kind == "alert" || playing.kind == "cue") "announcing" else "speaking"
        !connected -> "off"
        else -> towerPhase?.takeIf { it.isNotBlank() } ?: "idle"
    }

    /**
     * The card that says what's wrong with the connection, or null when
     * there's nothing to say. A retry in flight ([Link.Connecting] after a
     * failure) keeps the same card, so it doesn't blink out on every attempt
     * while the tower is away.
     */
    fun connectionNotice(link: Link): ConnectionNoticeUi? = when (link) {
        is Link.Retrying -> ConnectionNoticeUi("${link.reason} Trying again in ${link.seconds} s.", NoticeAction.Retry, scan = otherNetwork(link.reason))
        is Link.Connecting -> link.failing?.let { ConnectionNoticeUi("$it Trying again now.", NoticeAction.Retry, scan = otherNetwork(it)) }
        is Link.Revoked -> ConnectionNoticeUi("This phone isn't paired any more. Run “tower phone pair” on the Mac and pair again.", NoticeAction.Repair)
        is Link.CertificateChanged -> ConnectionNoticeUi(
            "The tower's certificate isn't the one this phone paired with. If you remade it, pair again; otherwise someone may be in between.",
            NoticeAction.Repair,
        )
        is Link.Offline -> ConnectionNoticeUi(offlineWords(link), NoticeAction.Connect)
        is Link.Live, Link.Idle, Link.Unpaired -> null
    }

    /**
     * The same on one line at the top of every screen: that the Mac can't be
     * reached and when what is shown is from ([heardAt], 0: nothing yet). The
     * rest ([connectionNotice]) is a tap away. Null while all is well.
     */
    fun line(link: Link, heardAt: Long, clock: (Long) -> String = { dayClock(it) }): String? {
        val notice = connectionNotice(link) ?: return null
        val what = when {
            notice.action == NoticeAction.Repair -> "This phone has to be paired again."
            offGrid(link) -> "This phone has no network."
            else -> "Can't reach the Mac."
        }
        return if (heardAt > 0) "$what Showing ${clock(heardAt)}" else what
    }

    /**
     * The calm card while the phone has stopped trying: "The Mac is offline.
     * The phone stopped trying at 18:05, so it doesn't wake or drain the
     * battery; it tries again when you open the app, or tap Connect."
     */
    fun offlineWords(link: Link.Offline, clock: (Long) -> String = { dayClock(it) }): String =
        "The Mac is offline. The phone stopped trying" + (if (link.sinceMs > 0) " (no answer since ${clock(link.sinceMs)})" else "") +
            ", so it doesn't wake or drain the battery; it tries again when you open the app, or tap Connect."

    /** The phone itself is off every network: nothing about the Mac. */
    fun offGrid(link: Link): Boolean = when (link) {
        is Link.Retrying -> link.reason
        is Link.Connecting -> link.failing
        is Link.Offline -> link.reason
        else -> null
    } == dev.herdertower.phone.data.RouteWords.NO_NETWORK

    private fun otherNetwork(reason: String) = reason.startsWith(dev.herdertower.phone.data.RouteWords.OTHER_NETWORK)
}
