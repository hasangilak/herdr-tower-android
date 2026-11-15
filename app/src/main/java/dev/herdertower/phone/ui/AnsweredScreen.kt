package dev.herdertower.phone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.herdertower.phone.api.AnsweredResponse
import dev.herdertower.phone.api.AnsweredRow
import dev.herdertower.phone.api.ScoringApi
import dev.herdertower.phone.data.TowerSession

/**
 * What the tower answered for the user, newest first: each with who asked,
 * when, the question, the answer, why, and its risk and confidence (amber
 * for a risk above low); over them, how the tower decides what to answer.
 */
@Composable
fun AnsweredScreen(session: TowerSession, onBack: () -> Unit) {
    var data by remember { mutableStateOf<AnsweredResponse?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        session.answered().onSuccess { data = it }.onFailure { error = TowerSession.describe(it) }
    }
    val rows = data?.answered.orEmpty()
    Column(Modifier.fillMaxSize()) {
        TopBar("Answered for you", data?.let { "${rows.size} lately" + (it.preset?.let { p -> " · $p" } ?: "") } ?: "Reading…", onBack = onBack)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            data?.let { d ->
                item(key = "how") {
                    Text(ScoringApi.thresholdsLine(d.scoring), Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = tc.muted)
                }
            }
            error?.let { e -> item(key = "error") { EmptyBox("Couldn't read what was answered: $e") } }
            if (data != null && rows.isEmpty()) item(key = "none") { EmptyBox("Nothing was answered for you lately: every question came to your queue.") }
            items(rows, key = { "${it.at}|${it.session}|${it.text.hashCode()}" }) { AnsweredCard(it) }
        }
    }
}

@Composable
private fun AnsweredCard(r: AnsweredRow) {
    val p = ScoringApi.parseAnswered(r.text)
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(tc.card).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(r.space?.takeIf { it.isNotBlank() }, r.name?.takeIf { it.isNotBlank() } ?: r.session).joinToString(" › "),
                Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = tc.faint, maxLines = 1,
            )
            if (r.at > 0) Text(dayClock(r.at), style = MaterialTheme.typography.labelSmall, color = tc.faint)
        }
        Text(p.question, style = MaterialTheme.typography.titleSmall, color = tc.text, fontWeight = FontWeight.SemiBold)
        if (p.answer.isNotEmpty()) Text("Answered: ${p.answer}", style = MaterialTheme.typography.bodyMedium, color = tc.live, fontWeight = FontWeight.Medium)
        if (p.because.isNotEmpty()) Text("Why: ${p.because}", style = MaterialTheme.typography.bodyMedium, color = tc.muted)
        ScoringApi.badge(p).takeIf { it.isNotEmpty() }?.let { b ->
            Text(
                b.replaceFirstChar { it.uppercase() } + (p.riskWhy.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = if (p.risk != null && p.risk != "low") tc.decisionInk else tc.faint,
            )
        }
    }
}
