package org.kreatrix.pushswirl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Import reads export files entry by entry and reports what it had to leave out. */
class ImportReadTest {

    private fun session(id: String, timestamp: String = "2026-10-27T18:30:00+01:00") = """
        { "id": "$id", "timestamp": "$timestamp", "totalSeconds": 600,
          "phases": [ { "size": "MEDIUM", "ttdSeconds": 60, "dilationMinutes": 10 } ] }
    """

    private fun export(sessions: String, extra: String = "") =
        """{ "exportDate": "2026-10-28T09:21:48+01:00", "appVersion": "1.19", $extra "sessions": [ $sessions ] }"""

    @Test
    fun cleanFileDropsNothing() {
        val read = readExport(export("${session("a")}, ${session("b")}"))!!
        assertEquals(listOf("a", "b"), read.sessions.map { it.id })
        assertTrue(read.dropped.isEmpty())
        assertNull(read.milestones)
        assertEquals(10, read.sessions.first().config.medium)
    }

    @Test
    fun badSessionsAreLeftOutAndCounted() {
        val noId = """{ "timestamp": "2026-10-27T18:30:00+01:00", "totalSeconds": 1, "phases": [] }"""
        val noPhaseSize = """{ "id": "x", "timestamp": "2026-10-27T18:30:00+01:00", "totalSeconds": 1,
            "phases": [ { "ttdSeconds": 1 } ] }"""
        val wrongType = """{ "id": "y", "timestamp": "2026-10-27T18:30:00+01:00", "totalSeconds": "lots", "phases": [] }"""
        val read = readExport(export("${session("a")}, $noId, $noPhaseSize, $wrongType, ${session("bad-date", "yesterday")}, 7"))!!
        assertEquals(listOf("a"), read.sessions.map { it.id })
        assertEquals(listOf("5 sessions"), read.dropped)
    }

    @Test
    fun badTagsMilestonesSizesAndDay0AreReported() {
        val extra = """
            "day0Date": "not a date",
            "tags": [ { "id": "t1", "name": "Good", "color": "GREEN" }, { "id": "t2", "name": "Odd", "color": "PURPLE" } ],
            "milestones": [ { "date": "2026-01-01T00:00:00+01:00", "comment": "start" }, { "date": "soon" } ],
            "sizes": [ { "name": "No id", "color": "TEAL" } ],
        """
        val read = readExport(export(session("a"), extra))!!
        assertEquals(listOf("t1"), read.tags.map { it.id })
        assertEquals(listOf("start"), read.milestones!!.map { it.comment })
        assertNull(read.day0Date)
        assertEquals(listOf("1 tag", "1 milestone", "1 custom size", "the Day 0 date"), read.dropped)
    }

    @Test
    fun listOfWrongTypeIsReported() {
        val read = readExport(export(session("a"), """ "tags": "none", """))!!
        assertEquals(listOf("the tag list"), read.dropped)
        assertEquals(1, read.sessions.size)
    }

    @Test
    fun validDay0IsRead() {
        val read = readExport(export(session("a"), """ "day0Date": "2026-01-01T00:00:00+01:00", """))!!
        assertNotNull(read.day0Date)
        assertTrue(read.dropped.isEmpty())
    }

    @Test
    fun notAnExportGivesNull() {
        assertNull(readExport("garbage {"))
        assertNull(readExport("[1, 2]"))
        assertNull(readExport("""{ "sessions": "none" }"""))
    }

    @Test
    fun countOfPluralizes() {
        assertEquals("1 row", countOf(1, "row"))
        assertEquals("3 rows", countOf(3, "row"))
    }
}
