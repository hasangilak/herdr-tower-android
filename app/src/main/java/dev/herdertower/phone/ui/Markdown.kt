package dev.herdertower.phone.ui

/**
 * The markdown the tower's typed answers and GitHub's descriptions use:
 * **bold**, *italic*, `code`, [links](https://…) and bare URLs, `-`/`*`
 * bullets, checklists, numbered lists, headings, tables and fenced code.
 * Unclosed markers stay as text.
 */
object Markdown {
    data class Run(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val code: Boolean = false,
        val url: String? = null,
    )

    sealed interface Block {
        data class Paragraph(val runs: List<Run>) : Block
        data class Heading(val runs: List<Run>) : Block
        /** [done]: a checklist's item, ticked or not; null for a plain bullet. */
        data class Bullet(val runs: List<Run>, val depth: Int, val done: Boolean? = null) : Block
        data class Numbered(val number: String, val runs: List<Run>, val depth: Int) : Block
        data class Code(val text: String) : Block
        /** A table: its header's cells, and each row's. */
        data class Table(val head: List<List<Run>>, val rows: List<List<List<Run>>>) : Block
    }

    private val BULLET = Regex("""^(\s*)[-*•+]\s+(.*)$""")
    private val NUMBER = Regex("""^(\s*)(\d{1,3})[.)]\s+(.*)$""")
    private val HEADING = Regex("""^#{1,6}\s+(.*)$""")
    private val TICK = Regex("""^\[([ xX])]\s+(.*)$""")
    private val QUOTE = Regex("""^\s*>\s?""")
    private val RULE = Regex("""^\s*([-*_])(\s*\1){2,}\s*$""")
    private val TABLE_RULE = Regex("""^\s*\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)+\|?\s*$|^\s*\|\s*:?-+:?\s*\|\s*$""")
    private val HIDDEN = Regex("""<!--.*?(-->|\z)""", RegexOption.DOT_MATCHES_ALL)

    /** A line at least this long that goes on in the next one was wrapped by its writer's editor. */
    private const val WRAPPED = 50

    /**
     * A description or a session's message, written for a wide window: a
     * line its editor wrapped goes on as one sentence, GitHub's hidden
     * comments are out, a picture is a link to it.
     */
    fun document(text: String): List<Block> =
        parse(shown(text).replace("![](", "![picture](").replace("![", "["), reflow = true)

    /** [text] without GitHub's hidden comments. */
    fun shown(text: String): String = text.replace(HIDDEN, "")

    /** A table row's cells; a `|` inside `code` or written `\|` is the cell's own. */
    private fun cells(line: String): List<String> {
        val out = mutableListOf<String>()
        val cell = StringBuilder()
        var code = false
        val t = line.trim().removePrefix("|")
        var i = 0
        while (i < t.length) {
            val c = t[i]
            when {
                c == '\\' && i + 1 < t.length && t[i + 1] == '|' -> { cell.append('|'); i++ }
                c == '|' && !code -> { out += cell.toString().trim(); cell.setLength(0) }
                else -> { if (c == '`') code = !code; cell.append(c) }
            }
            i++
        }
        if (cell.isNotBlank()) out += cell.toString().trim()
        return out
    }

    fun parse(text: String, reflow: Boolean = false): List<Block> {
        val blocks = mutableListOf<Block>()
        val para = mutableListOf<String>()
        fun flush() {
            if (para.isNotEmpty()) blocks += Block.Paragraph(inline(
                if (!reflow) para.joinToString("\n")
                else para.drop(1).foldIndexed(para[0].trim()) { k, all, line -> all + (if (para[k].length >= WRAPPED) " " else "\n") + line.trim() },
            ))
            para.clear()
        }
        // A list item's text as written, until its last line is in: the lines under it, indented, go on with it.
        var item: String? = null
        val lines = text.replace("\r\n", "\n").split("\n")
        var i = 0
        while (i < lines.size) {
            val line = if (reflow) lines[i].replace(QUOTE, "") else lines[i]
            val goesOn = item
            item = null
            if (i + 1 < lines.size && line.contains('|') && TABLE_RULE.matches(lines[i + 1])) {
                flush()
                val head = cells(line)
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) rows += cells(lines[i++])
                blocks += Block.Table(head.map(::inline), rows.map { r -> List(head.size) { inline(r.getOrElse(it) { "" }) } })
                continue
            }
            if (line.trimStart().startsWith("```")) {
                flush()
                val body = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) body += lines[i++]
                blocks += Block.Code(body.joinToString("\n"))
                i++
                continue
            }
            val b = BULLET.matchEntire(line)
            val n = NUMBER.matchEntire(line)
            val h = HEADING.matchEntire(line)
            when {
                line.isBlank() -> flush()
                reflow && RULE.matches(line) -> flush()
                b != null && b.groupValues[2].isNotBlank() -> {
                    flush()
                    val tick = TICK.matchEntire(b.groupValues[2])
                    item = tick?.groupValues?.get(2) ?: b.groupValues[2]
                    blocks += Block.Bullet(inline(item), b.groupValues[1].length / 2, tick?.let { it.groupValues[1] != " " })
                }
                n != null -> {
                    flush()
                    item = n.groupValues[3]
                    blocks += Block.Numbered(n.groupValues[2], inline(item), n.groupValues[1].length / 2)
                }
                // Indented under a list item: the rest of it, not a paragraph of its own.
                goesOn != null && line.startsWith("  ") && h == null -> {
                    item = goesOn + " " + line.trim()
                    blocks[blocks.lastIndex] = when (val was = blocks.last()) {
                        is Block.Bullet -> was.copy(runs = inline(item))
                        is Block.Numbered -> was.copy(runs = inline(item))
                        else -> was
                    }
                }
                h != null -> {
                    flush()
                    blocks += Block.Heading(inline(h.groupValues[1]))
                }
                else -> para += line
            }
            i++
        }
        flush()
        return blocks
    }

    fun inline(s: String): List<Run> {
        val out = mutableListOf<Run>()
        inline(s, false, false, out)
        // Merge neighbours with the same style.
        val merged = mutableListOf<Run>()
        for (r in out) {
            val last = merged.lastOrNull()
            if (last != null && last.copy(text = "") == r.copy(text = "")) merged[merged.lastIndex] = last.copy(text = last.text + r.text) else merged += r
        }
        return merged
    }

    private fun inline(s: String, bold: Boolean, italic: Boolean, out: MutableList<Run>) {
        val buf = StringBuilder()
        fun flush() {
            if (buf.isNotEmpty()) out += Run(buf.toString(), bold, italic)
            buf.setLength(0)
        }
        var i = 0
        while (i < s.length) {
            val c = s[i]
            // `code`
            if (c == '`') {
                val close = s.indexOf('`', i + 1)
                if (close > i + 1) {
                    flush()
                    out += Run(s.substring(i + 1, close), bold, italic, code = true)
                    i = close + 1
                    continue
                }
            }
            // **bold** / __bold__
            if ((s.startsWith("**", i) || s.startsWith("__", i)) && i + 2 < s.length && !s[i + 2].isWhitespace()) {
                val mark = s.substring(i, i + 2)
                val close = s.indexOf(mark, i + 2)
                if (close > i + 2 && !s[close - 1].isWhitespace()) {
                    flush()
                    inline(s.substring(i + 2, close), true, italic, out)
                    i = close + 2
                    continue
                }
            }
            // *italic* / _italic_ (an underscore only at word edges, so snake_case stays)
            if ((c == '*' || (c == '_' && (i == 0 || !s[i - 1].isLetterOrDigit()))) && i + 1 < s.length && !s[i + 1].isWhitespace() && s[i + 1] != c) {
                var close = s.indexOf(c, i + 1)
                while (close > 0 && (s[close - 1].isWhitespace() || (c == '_' && close + 1 < s.length && s[close + 1].isLetterOrDigit()))) {
                    close = s.indexOf(c, close + 1)
                }
                if (close > i + 1) {
                    flush()
                    inline(s.substring(i + 1, close), bold, true, out)
                    i = close + 1
                    continue
                }
            }
            // [text](url)
            if (c == '[') {
                val mid = s.indexOf("](", i + 1)
                val end = if (mid > 0) s.indexOf(')', mid + 2) else -1
                if (mid > i + 1 && end > mid + 2) {
                    flush()
                    out += Run(s.substring(i + 1, mid), bold, italic, url = s.substring(mid + 2, end).trim())
                    i = end + 1
                    continue
                }
            }
            // bare http(s) URLs
            if ((s.startsWith("https://", i) || s.startsWith("http://", i)) && (i == 0 || !s[i - 1].isLetterOrDigit())) {
                var end = i
                while (end < s.length && !s[end].isWhitespace()) end++
                while (end > i && s[end - 1] in ".,;:!?)'\"") end--
                flush()
                val url = s.substring(i, end)
                out += Run(url, bold, italic, url = url)
                i = end
                continue
            }
            buf.append(c)
            i++
        }
        flush()
    }
}
