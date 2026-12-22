package dev.herdertower.phone.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every text colour of the new look can be read (4.5:1) on every ground it can stand on. */
class ThemeContrastTest {
    private fun ratio(ink: Color, ground: Color): Float {
        val a = ink.compositeOver(ground).luminance()
        val b = ground.luminance()
        return (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
    }

    /** The backdrop with each phase's glow at its strongest, bare and under a card, the open card and an answer on it; and the sheets. */
    private fun grounds(t: TowerColors): Map<String, Color> {
        val glows = listOf("listening", "speaking", "announcing", "blocked", "thinking", "off", "idle").associateWith { glowFor(it, false) }
        val bare = buildMap {
            put("top", t.bgTop)
            put("middle", t.bgMid)
            put("bottom", t.bgBottom)
            glows.forEach { (phase, c) ->
                put("top, $phase", c.copy(alpha = t.glow).compositeOver(t.bgTop))
                // It fades on the way down: half of it is more than what is left at the middle.
                put("middle, $phase", c.copy(alpha = t.glow / 2).compositeOver(t.bgMid))
            }
        }
        val open = t.card.copy(alpha = (t.card.alpha * 1.7f).coerceAtMost(1f))
        val sheets = listOf(t.sheet, t.field, if (t.dark) CALM_RAISED_DARK else CALM_RAISED_LIGHT)
        return bare +
            bare.map { (n, g) -> "a card on $n" to t.card.compositeOver(g) } +
            bare.map { (n, g) -> "the open card on $n" to open.compositeOver(g) } +
            bare.map { (n, g) -> "an answer on $n" to t.text.copy(alpha = 0.06f).compositeOver(open.compositeOver(g)) } +
            sheets.mapIndexed { i, c -> "sheet $i" to c }
    }

    private fun check(name: String, t: TowerColors) {
        val inks = mapOf(
            "text" to t.text, "muted" to t.muted, "faint" to t.faint, "live" to t.live, "working" to t.working, "done" to t.done, "blocked" to t.blocked,
            "failed" to t.failed, "idle" to t.idle, "decisionInk" to t.decisionInk, (if (t.dark) "accentHi" to t.accentHi else "accent" to t.accent),
        )
        val low = inks.flatMap { (i, ink) -> grounds(t).mapNotNull { (g, ground) -> ratio(ink, ground).takeIf { it < 4.5f }?.let { "$name: $i on $g is only %.2f:1".format(it) } } }
        assertTrue(low.joinToString("\n"), low.isEmpty())
        // Words on a filled button or badge.
        val fills = mapOf("decision" to (t.onDecision to t.decision), "badge" to (t.onBadge to t.badge), "talk" to (t.onTalk to t.talk), "live" to (t.onLive to t.live), "failed" to (t.onFailed to t.failed), "merge" to (t.bgTop to t.text), "hearing" to (t.onHearing to t.hearing), "idle" to (t.onIdle to t.idle), "accent" to (t.onAccent to t.accent), "bubble" to (t.onBubble to t.bubbleTop), "a terminal" to (t.screenText to t.screen), "its error" to (t.failedOnScreen to t.screen),
            "code" to (t.codeText to t.code), "code on the ground" to (t.codeText to t.codeOnGround), "a warning" to (t.failed to t.code), "Show it all" to (t.faint to t.code), "a line of a diff" to (t.muted to t.code),
            "an added line" to (t.done to t.done.copy(alpha = t.diffTint).compositeOver(t.code)), "a removed line" to (t.failed to t.failed.copy(alpha = t.diffTint).compositeOver(t.code)))
        fills.forEach { (n, p) -> assertTrue("$name: words on $n are only ${ratio(p.first, p.second)}:1", ratio(p.first, p.second) >= 4.5f) }
    }

    @Test fun darkCanBeRead() = check("dark", CalmDark)

    @Test fun lightCanBeRead() = check("light", CalmLight)

    /** On a card, as the design asks. */
    @Test fun aCardIsReadEasily() = listOf(CalmDark, CalmLight).forEach { t ->
        listOf(t.text, t.muted, t.faint, t.live, t.done, t.failed, t.decisionInk).forEach { assertTrue("$it on ${t.card} is only ${ratio(it, t.card)}:1", ratio(it, t.card) >= 6.0f) }
    }

    @Test fun eachStatusHasItsOwnColour() = listOf(CalmDark, CalmLight).forEach { t ->
        assertTrue(listOf(t.decisionInk, t.live, t.done, t.failed).distinct().size == 4)
        assertTrue(t.ok == t.done && t.status("blocked") == t.decisionInk && t.pending == t.live)
    }
}
