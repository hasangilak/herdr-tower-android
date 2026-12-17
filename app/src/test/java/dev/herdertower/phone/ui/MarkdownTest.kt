package dev.herdertower.phone.ui

import dev.herdertower.phone.ui.Markdown.Block
import dev.herdertower.phone.ui.Markdown.Run
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTest {
    @Test fun boldItalicCodeAndLinks() {
        assertEquals(
            listOf(Run("api is "), Run("blocked", bold = true), Run(", run "), Run("tower ls", code = true), Run(" or see "), Run("docs", url = "https://x.dev/a"), Run(".")),
            Markdown.inline("api is **blocked**, run `tower ls` or see [docs](https://x.dev/a)."),
        )
        assertEquals(listOf(Run("a "), Run("soft", italic = true), Run(" word")), Markdown.inline("a *soft* word"))
        assertEquals(listOf(Run("very ", bold = true), Run("much", bold = true, italic = true)), Markdown.inline("**very _much_**"))
    }

    @Test fun bareUrlsAndSnakeCaseAndStrayMarkers() {
        assertEquals(listOf(Run("see "), Run("https://example.com/x", url = "https://example.com/x"), Run(".")), Markdown.inline("see https://example.com/x."))
        assertEquals(listOf(Run("my_var_name stays")), Markdown.inline("my_var_name stays"))
        assertEquals(listOf(Run("2 * 3 and **open")), Markdown.inline("2 * 3 and **open"))
    }

    @Test fun listsHeadingsAndCode() {
        val md = """
            ## Status
            Three sessions:
            - **api**: blocked
            - web: working
              - building
            1. Approve api
            2) Wait

            ```
            npm run migrate
            ```
        """.trimIndent()
        assertEquals(
            listOf(
                Block.Heading(listOf(Run("Status"))),
                Block.Paragraph(listOf(Run("Three sessions:"))),
                Block.Bullet(listOf(Run("api", bold = true), Run(": blocked")), 0),
                Block.Bullet(listOf(Run("web: working")), 0),
                Block.Bullet(listOf(Run("building")), 1),
                Block.Numbered("1", listOf(Run("Approve api")), 0),
                Block.Numbered("2", listOf(Run("Wait")), 0),
                Block.Code("npm run migrate"),
            ),
            Markdown.parse(md),
        )
    }

    @Test fun plainTextIsOneParagraph() {
        assertEquals(listOf(Block.Paragraph(listOf(Run("Nothing is blocked.\nAll good.")))), Markdown.parse("Nothing is blocked.\nAll good."))
    }

    private fun p(s: String) = Block.Paragraph(listOf(Run(s)))

    @Test fun aDescriptionsWrappedLinesAreOneSentence() {
        val body = "<!-- what changes -->\nA shop that has it switched on shows it as a third choice in\nthe checkout, next to the others.\n\nBefore: two\nAfter: three\n\n---\n> quoted\n\n![a shot](https://x.dev/a.png)"
        assertEquals(
            listOf(p("A shop that has it switched on shows it as a third choice in the checkout, next to the others."), p("Before: two\nAfter: three"), p("quoted"), Block.Paragraph(listOf(Run("a shot", url = "https://x.dev/a.png")))),
            Markdown.document(body),
        )
        // The tower's own typed answers keep the lines they were given.
        assertEquals(listOf(p("A shop that has it switched on shows it as a third choice in\nthe checkout.")), Markdown.parse("A shop that has it switched on shows it as a third choice in\nthe checkout."))
    }

    @Test fun checklistsAndWhatGoesOnUnderAnItem() {
        assertEquals(
            listOf(
                Block.Bullet(listOf(Run("ran the tests")), 0, done = true),
                Block.Bullet(listOf(Run("the greyed one says \"Ask the shop\" under it")), 1),
                Block.Bullet(listOf(Run("the e-mail in German")), 0, done = false),
                Block.Numbered("1", listOf(Run("adds two columns, no more")), 0),
                p("after"),
            ),
            Markdown.parse("- [x] ran the tests\n  - the greyed one says\n    \"Ask the shop\" under it\n- [ ] the e-mail in German\n1. adds two columns,\n   no more\n\nafter"),
        )
    }

    @Test fun tablesHaveEveryCell() {
        val c = { s: String -> if (s.isEmpty()) emptyList() else listOf(Run(s)) }
        assertEquals(
            listOf(
                p("Seen by:"),
                Block.Table(listOf(c(""), c("Standard"), c("Express")), listOf(
                    listOf(c("Price"), c("by weight"), listOf(Run("a|b", code = true))),
                    listOf(c("Mail"), c("same | old"), c("")),
                )),
                p("done"),
            ),
            Markdown.parse("Seen by:\n| | Standard | Express |\n|---|:---:|---|\n| Price | by weight | `a|b` |\n| Mail | same \\| old |\n\ndone"),
        )
        // A line with a bar in it is no table.
        assertEquals(listOf(p("a | b")), Markdown.parse("a | b"))
    }
}
