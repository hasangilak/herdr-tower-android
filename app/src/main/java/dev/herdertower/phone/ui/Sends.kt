package dev.herdertower.phone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.herdertower.phone.api.Decision
import dev.herdertower.phone.api.DecisionSends
import dev.herdertower.phone.api.DecisionsApi
import dev.herdertower.phone.api.Pr
import dev.herdertower.phone.api.Question

/** What an answer sends beyond its words: a short text stands in its button, a long one is read on a page of its own. */
object SendsModel {
    /** A text up to this long is whole in the button. */
    private const val SHORT = 90

    private fun inButton(e: DecisionSends) = e.note.isBlank() && e.text.trim().let { it.length <= SHORT && '\n' !in it }

    /** Under the words of [d]'s [i]th answer; null: it sends what it says, or its tower doesn't tell. */
    fun line(d: Decision, i: Int): String? {
        val all = DecisionsApi.sendsOf(d, i)
        return when {
            all.isEmpty() -> null
            all.size == 1 && inButton(all.first()) -> "Sends \u201c${all.first().text.trim()}\u201d"
            else -> MORE
        }
    }

    /**
     * What a button's own words don't say all of, in the order of the buttons; a merge card's are those of the PRs in [offered], and
     * a card that is answered with its session's question [set] has that one's.
     */
    fun toRead(d: Decision, offered: Set<String> = emptySet(), set: Question? = null): List<DecisionSends> =
        if (set != null) toRead(DecisionModel.blockedCard(set))
        else if (d.kind == "merge") d.sends.orEmpty().filter { it.choice == null && it.question in offered }
        else DecisionModel.answerOrder(d).flatMap { i -> DecisionsApi.sendsOf(d, i).let { all -> if (all.all(::inButton) && all.size <= 1) emptyList() else all } }

    /** The PRs of [d] whose own button is on the card. */
    fun offered(d: Decision, known: Map<String, Pr>, on: Boolean, steps: Map<String, ResolveStep>): Set<String> =
        d.prs.map { it.key }.filter { k -> known[k]?.let { PrModel.resolveOffer(it, on, steps[it.id]) } != null }.toSet()

    /** The words of the line that opens the page for [all]. */
    fun open(all: List<DecisionSends>): String =
        all.map { it.label }.distinct().singleOrNull()?.takeIf { it.isNotBlank() && it.length <= 24 }?.let { "Read what \u201c$it\u201d sends\u2026" } ?: "Read what the answers send\u2026"

    /** Over one text on that page: which button's it is, and of which question or PR ("o/app#12" is said as "#12"). */
    fun head(e: DecisionSends): String = "\u201c${e.label.trim()}\u201d" + if (e.choice == null && '#' in e.question) " on #${e.question.substringAfterLast('#')}" else ""
    fun question(e: DecisionSends): String? = e.question.trim().takeIf { e.choice != null && it.isNotEmpty() }

    const val MORE = "Sends more than it says"
}

/** The line above the answers that opens what they send, where a button can't hold it. It is there from the start, so nothing moves by it. */
@Composable
fun SendsRow(d: Decision, all: List<DecisionSends>, modifier: Modifier = Modifier) {
    if (all.isEmpty()) return
    var open by remember(d.id) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = modifier.heightIn(min = 48.dp).offset(x = (-12).dp)) { Text(SendsModel.open(all), color = if (tc.calm) tc.accentHi else tc.text, fontWeight = FontWeight.Medium) }
    if (open) SendsSheet(all) { open = false }
}

/** Every text whole and to the letter, with what its button does besides: only to read, no answer is given here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SendsSheet(all: List<DecisionSends>, onDismiss: () -> Unit) {
    CoversCards()
    ModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = tc.sheet,
        properties = ModalBottomSheetProperties(isAppearanceLightStatusBars = !tc.dark, isAppearanceLightNavigationBars = !tc.dark),
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("What is sent, word for word", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, color = tc.text, fontWeight = FontWeight.SemiBold)
            all.forEach { e ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SendsModel.question(e)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = tc.muted) }
                    Text(SendsModel.head(e), Modifier.semantics { heading() }, style = MaterialTheme.typography.bodyLarge, color = tc.text, fontWeight = FontWeight.SemiBold)
                    // Plain, never as Markdown: a link's address or a hidden comment in it is sent too.
                    Text(e.text, Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(tc.text.copy(alpha = 0.05f)).padding(14.dp), style = MaterialTheme.typography.bodyMedium, color = tc.text)
                    if (e.note.isNotBlank()) Text(e.note.trim(), style = MaterialTheme.typography.bodyMedium, color = tc.muted)
                }
            }
        }
    }
}
