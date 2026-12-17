package dev.herdertower.phone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.herdertower.phone.api.DecisionPr

/** What a merge card says a PR does, as the Mac's card says it (herder-tower `describe::about`). */
object DescriptionModel {
    sealed interface About {
        /** Its description in one or two sentences. */
        data class Summary(val text: String) : About
        /** Its description's opening words, while the summary is being made. */
        data class Opening(val text: String) : About
        /** GitHub says it has none ([asked]: its session was asked to write one). */
        data class Missing(val asked: Boolean) : About
    }

    /** Null: the tower hasn't looked (or is older than descriptions). */
    fun about(p: DecisionPr): About? {
        val body = p.body?.trim() ?: return null
        return when {
            body.isEmpty() -> About.Missing(p.askedBody)
            p.summary.isNotBlank() -> About.Summary(p.summary.trim())
            else -> About.Opening(opening(body))
        }
    }

    /** "No description on GitHub. The tower asked its session to write one." */
    fun missingLine(asked: Boolean): String =
        "No description on GitHub." + if (asked) " The tower asked its session to write one." else ""

    /** The first paragraph of prose (headings skipped), its markdown marks left out: whole sentences of it, short enough to show whole. */
    fun opening(body: String): String {
        // Its hidden comments, headings and tables aren't prose; a list's items are sentences of their own.
        val lines = Markdown.shown(body).lines().filterNot { it.trimStart().startsWith("#") }
            .map { l -> if (l.trimStart().startsWith("|")) false to "" else Regex("""^\s*([-*]|\d+[.)])\s""").containsMatchIn(l) to plain(l) }
            .dropWhile { it.second.isEmpty() }.takeWhile { it.second.isNotEmpty() }
        val para = lines.fold("") { all, (item, line) ->
            all + (if (item && all.lastOrNull()?.let { it.isLetterOrDigit() || it in ")\"" } == true) "." else "") + (if (all.isEmpty()) "" else " ") + line
        }
        return whole(para, 220)
    }

    /** As many whole sentences of [s] as fit in [max] characters, else its words up to there. */
    fun whole(s: String, max: Int): String {
        if (s.length <= max) return s
        val head = s.take(max)
        val end = Regex("""[.!?](?= )""").findAll(head).lastOrNull()?.range?.last
        if (end != null) return head.take(end + 1)
        return head.substringBeforeLast(' ').trimEnd(',', ';', ':', ' ') + "…"
    }

    /** A line of markdown as plain words: no heading, list or quote marks, no emphasis or code ticks. */
    fun plain(line: String): String {
        val t = line.trim().trimStart('#', '>', ' ')
        val u = t.removePrefix("- ").let { if (it === t) t.removePrefix("* ") else it }
        return u.replace(Regex("""^\[[ xX]]\s+"""), "").replace("**", "").replace("`", "").trim()
    }
}

/**
 * A merge card's PR: its title ([titled]), what it does (its summary, else
 * its description's opening sentences, else that it has none), and its
 * whole description on request. Everything whole, on the card's own edge.
 */
@Composable
fun PrAbout(p: DecisionPr, modifier: Modifier = Modifier, titled: Boolean = false) {
    val about = DescriptionModel.about(p)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (titled && p.title.isNotBlank()) Text(
            "#${p.number}  ${p.title.trim()}", style = MaterialTheme.typography.bodyMedium, color = tc.muted, fontWeight = FontWeight.Medium,
        )
        when (about) {
            is DescriptionModel.About.Summary -> Text(about.text, style = MaterialTheme.typography.bodyLarge, color = tc.text)
            is DescriptionModel.About.Opening -> Text(about.text, style = MaterialTheme.typography.bodyLarge, color = tc.muted)
            is DescriptionModel.About.Missing -> Text(DescriptionModel.missingLine(about.asked), style = MaterialTheme.typography.bodyMedium, color = tc.decisionInk)
            null -> {}
        }
        p.body?.takeIf { it.isNotBlank() }?.let { ReadMore(p.key, "Full description", it) }
    }
}

/** A line that opens [text] whole under it, and folds it again: markdown, as a description or a message is written, or [code] as it is. */
@Composable
fun ReadMore(key: String, what: String, text: String, modifier: Modifier = Modifier, code: Boolean = false) {
    var open by rememberSaveable(key) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            if (open) "Hide it ▴" else "$what ▾",
            Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClickLabel = if (open) "Hide it" else what) { open = !open }
                .heightIn(min = 36.dp).padding(vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge, color = tc.live, fontWeight = FontWeight.SemiBold,
        )
        if (open && code) Text(
            text, Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(tc.screen).padding(12.dp),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = tc.screenText,
        ) else if (open) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(tc.text.copy(alpha = 0.05f)).padding(14.dp)) {
            MarkdownText(text, tc.text, style = MaterialTheme.typography.bodyMedium, document = true)
        }
    }
}
