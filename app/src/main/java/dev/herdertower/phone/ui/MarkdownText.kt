package dev.herdertower.phone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Renders [text]'s markdown (see [Markdown]) in [color]; links are tappable.
 * [document]: a PR's description or a session's whole message, written for
 * a wide window (see [Markdown.document]).
 */
@Composable
fun MarkdownText(text: String, color: Color, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.bodyLarge, document: Boolean = false) {
    val tick = with(androidx.compose.ui.platform.LocalDensity.current) { 16.sp.toDp() }
    val blocks = remember(text, document) { if (document) Markdown.document(text) else Markdown.parse(text) }
    val codeBg = if (tc.dark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.06f)
    val link = tc.accentHi.takeIf { tc.dark } ?: tc.accent
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { b ->
            when (b) {
                is Markdown.Block.Paragraph -> Text(annotate(b.runs, codeBg, link), style = style, color = color)
                is Markdown.Block.Heading -> Text(annotate(b.runs, codeBg, link), style = style.copy(fontWeight = FontWeight.SemiBold), color = color)
                is Markdown.Block.Bullet -> Row(Modifier.padding(start = (12 * b.depth).dp)) {
                    if (b.done == null) Text("•", Modifier.width(16.dp), style = style, color = color)
                    // A checklist's item: done, or still open.
                    else Icon(
                        if (b.done) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank, if (b.done) "Done" else "Not done",
                        Modifier.padding(end = 6.dp, top = tick / 6).size(tick), tint = if (b.done) tc.live else color.copy(alpha = 0.6f),
                    )
                    Text(annotate(b.runs, codeBg, link), style = style, color = color)
                }
                is Markdown.Block.Numbered -> Row(Modifier.padding(start = (12 * b.depth).dp)) {
                    Text("${b.number}.", Modifier.width(24.dp), style = style, color = color)
                    Text(annotate(b.runs, codeBg, link), style = style, color = color)
                }
                is Markdown.Block.Table -> TableBlock(b, color, style, codeBg, link)
                is Markdown.Block.Code -> Text(
                    b.text,
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(codeBg).horizontalScroll(rememberScrollState()).padding(10.dp),
                    style = style.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp),
                    color = color, softWrap = false,
                )
            }
        }
    }
}

/**
 * A table on a phone's width, every cell whole: two columns stand beside
 * each other; with more, each row is a small block under its first cell,
 * a line per column ("Express   only where the shop has it").
 */
@Composable
private fun TableBlock(t: Markdown.Block.Table, color: Color, style: TextStyle, codeBg: Color, link: Color) {
    val wide = t.head.size > 2
    val line = color.copy(alpha = 0.16f)
    @Composable
    fun pair(a: List<Markdown.Run>, b: List<Markdown.Run>, quiet: Boolean, bold: Boolean = false) = Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(annotate(a, codeBg, link), Modifier.weight(0.36f), style = style, color = if (quiet) color.copy(alpha = 0.66f) else color, fontWeight = if (bold) FontWeight.SemiBold else null)
        Text(annotate(b, codeBg, link), Modifier.weight(0.64f), style = style, color = color, fontWeight = if (bold) FontWeight.SemiBold else null)
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).border(1.dp, line, RoundedCornerShape(10.dp))) {
        if (!wide && t.head.any { c -> c.any { it.text.isNotBlank() } }) Box(Modifier.background(codeBg).padding(horizontal = 10.dp, vertical = 7.dp)) {
            pair(t.head.getOrElse(0) { emptyList() }, t.head.getOrElse(1) { emptyList() }, quiet = false, bold = true)
        }
        t.rows.forEachIndexed { i, r ->
            if (i > 0) HorizontalDivider(color = line)
            Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (!wide) pair(r.getOrElse(0) { emptyList() }, r.getOrElse(1) { emptyList() }, quiet = false)
                else {
                    // Its first column names the row, under its own heading when it has one ("Step 1").
                    val name = t.head[0].joinToString("") { it.text }.trim()
                    val first = if (name.isNotEmpty() && r[0].sumOf { it.text.length } <= 3) listOf(Markdown.Run("$name ")) + r[0] else r[0]
                    Text(annotate(first, codeBg, link), style = style, color = color, fontWeight = FontWeight.SemiBold)
                    for (c in 1 until t.head.size) if (r[c].any { it.text.isNotBlank() }) pair(t.head[c], r[c], quiet = true)
                }
            }
        }
    }
}

fun annotate(runs: List<Markdown.Run>, codeBg: Color, link: Color): AnnotatedString = buildAnnotatedString {
    runs.forEach { r ->
        val span = SpanStyle(
            fontWeight = if (r.bold) FontWeight.SemiBold else null,
            fontStyle = if (r.italic) FontStyle.Italic else null,
            fontFamily = if (r.code) FontFamily.Monospace else null,
            background = if (r.code) codeBg else Color.Unspecified,
        )
        if (r.url != null) {
            withLink(LinkAnnotation.Url(r.url, TextLinkStyles(SpanStyle(color = link, textDecoration = TextDecoration.Underline)))) {
                withStyle(span) { append(r.text) }
            }
        } else {
            withStyle(span) { append(r.text) }
        }
    }
}
