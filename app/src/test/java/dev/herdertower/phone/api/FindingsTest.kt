package dev.herdertower.phone.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FindingsTest {
    private val space = """{"name":"checkout","goal":"Ship the voucher field","sessions":[],"needs":0}"""

    /** As herder-tower's `findings::line_view` writes it (tower-finding-queue), all invented. */
    private val line = """{"cap":4,"session_cap":0,"sessions":null,"at_work":5,"spaces":["bug-voucher","bug-search","bug-login","bug-export"],""" +
        """"full":"5 bug spaces at work, at most 4 at once","queued":[""" +
        """{"place":1,"id":"f12","title":"The total ignores a voucher added after the address","repo":"/src/shop","places":["src/cart.ts:40"],""" +
        """"space":"checkout","session":"t3","session_name":"checkout web","url":"https://claude.ai/code/artifact/0000-f12","writeup":"/state/findings/f12.md",""" +
        """"queued_at":1000,"again":2,"follows":"","error":"","tries":0,"stuck":false},""" +
        """{"place":2,"id":"f14","title":"Search drops the last letter typed","repo":"/src/shop","places":[],"space":"search","session":"t5","session_name":"",""" +
        """"url":"","writeup":"/state/findings/f14.md","queued_at":2000,"again":0,"follows":"f9","error":"its space didn't open: no session started","tries":3,"stuck":true}]}"""

    @Test fun theLineIsReadAsTheTowerSendsIt() {
        val m = MissionsApi.event("""{"spaces":[$space],"quiet":[],"closed_today":[],"findings":$line}""")!!
        assertEquals(listOf("checkout"), m.spaces.map { it.name })
        val l = FindingsApi.parse(m.findings)!!
        assertEquals(4L, l.cap)
        assertEquals(5L, l.atWork)
        assertNull(l.sessions)
        assertEquals("5 bug spaces at work, at most 4 at once", l.full)
        assertEquals(listOf("f12", "f14"), l.queued.map { it.id })
        val (first, second) = l.queued
        assertEquals(1, first.place)
        assertEquals("checkout", first.space)
        assertEquals("checkout web", first.sessionName)
        assertEquals("https://claude.ai/code/artifact/0000-f12", first.url)
        assertEquals(1000L, first.queuedAt)
        assertEquals(2, first.again)
        assertFalse(first.stuck)
        assertTrue(second.stuck)
        assertEquals(3, second.tries)
        assertEquals("its space didn't open: no session started", second.error)
        // The same from GET /v1/missions.
        val got = TowerJson.decodeFromString(MissionsResponse.serializer(), """{"spaces":[$space],"findings":$line}""")
        assertEquals(l, FindingsApi.parse(got.findings))
    }

    @Test fun aTowerWithoutTheLineShowsNothing() {
        val m = MissionsApi.event("""{"spaces":[$space],"quiet":[],"closed_today":[]}""")!!
        assertNull(m.findings)
        assertNull(FindingsApi.parse(m.findings))
        assertNull(FindingsApi.parse(MissionsApi.event("""{"spaces":[],"findings":null}""")!!.findings))
        // Room, and nobody waiting: a line with nothing in it (the section shows nothing).
        val empty = FindingsApi.parse(MissionsApi.event("""{"spaces":[],"findings":{"cap":4,"at_work":1,"full":null,"queued":[]}}""")!!.findings)!!
        assertTrue(empty.queued.isEmpty())
        assertNull(empty.full)
    }

    /** A line this app can't read (a newer tower, a fault) never costs the spaces; an entry it can't read is left out. */
    @Test fun aLineThisAppCantReadNeverLosesTheSpaces() {
        for (bad in listOf("\"soon\"", "[1,2]", """{"cap":"many","queued":[]}""")) {
            val m = MissionsApi.event("""{"spaces":[$space],"findings":$bad}""")
            assertNotNull("the missions with findings=$bad", m)
            assertEquals(listOf("checkout"), m!!.spaces.map { it.name })
            assertNull(FindingsApi.parse(m.findings))
        }
        val mixed = FindingsApi.parse(MissionsApi.event(
            """{"spaces":[$space],"findings":{"cap":4,"at_work":5,"queued":[{"place":"first","id":"f1"},{"place":2,"title":"no id"},{"place":3,"id":"f3","title":"Kept","stuck":null}]}}""",
        )!!.findings)!!
        assertEquals(listOf("f3"), mixed.queued.map { it.id })
        assertFalse(mixed.queued.single().stuck)
    }

    @Test fun aPausedLineIsReadWithWhatStillHoldsIt() {
        val paused = """{"cap":4,"at_work":2,"full":"the bug queue is paused","paused":true,"paused_at":1700,"room_full":"2 bug spaces at work, at most 2 at once","queued":[]}"""
        val l = FindingsApi.parse(MissionsApi.event("""{"spaces":[$space],"quiet":[],"closed_today":[],"findings":$paused}""")!!.findings)!!
        assertTrue(l.paused)
        assertEquals(1700L, l.pausedAt)
        assertEquals("2 bug spaces at work, at most 2 at once", l.roomFull)
        // A tower from before sends none of it: it plays.
        val old = FindingsApi.parse(MissionsApi.event("""{"spaces":[$space],"quiet":[],"closed_today":[],"findings":$line}""")!!.findings)!!
        assertFalse(old.paused)
        assertNull(old.roomFull)
        // Pause's answer: paused, changed, and the line after.
        val r = TowerJson.decodeFromString(QueuePaused.serializer(), """{"paused":true,"changed":true,"line":$paused}""")
        assertTrue(r.paused && r.changed)
        assertNotNull(FindingsApi.parse(r.line))
    }
}
