package dev.herdertower.phone.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadThroughTest {
    private val r = ReadThrough()
    private fun show(top: Int, bottom: Int, at: Long) { ReadThrough.View(top, bottom, 900, at).let { r.view = it; r.rested(it) } }

    @Test fun allOfItInViewIsReadAtOnce() {
        show(0, 900, 50)
        assertEquals(50L, r.doneAt)
    }

    @Test fun aLongOneIsReadPartByPart() {
        show(0, 400, 50)
        assertNull(r.doneAt)
        assertFalse(r.above)
        assertEquals("a little of the last part stays", 320, r.next(400))
        show(320, 720, 900)
        assertNull(r.doneAt)
        show(500, 900, 2_000)
        assertEquals(2_000L, r.doneAt)
        show(0, 400, 9_000)
        assertEquals("read once, it stays read", 2_000L, r.doneAt)
    }

    /** The field under it pulls the view to the end. */
    @Test fun itsEndAloneIsNotReading() {
        show(500, 900, 50)
        assertNull(r.doneAt)
        assertTrue("the way goes back up", r.above)
        assertEquals(0, r.next(400))
        show(0, 400, 900)
        show(500, 900, 1_700)
        assertNull("the middle wasn't there", r.doneAt)
    }
}
