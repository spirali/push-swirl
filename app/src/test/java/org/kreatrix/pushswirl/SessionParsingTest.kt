package org.kreatrix.pushswirl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stored session data must never crash loading; bad records are dropped and reported. */
class SessionParsingTest {

    private fun session(id: String, size: String = "SMALL") = """
        { "id": "$id", "config": { "small": 5 }, "totalSeconds": 60, "timestamp": 100000,
          "phases": [ { "size": "$size", "ttdSeconds": 30, "dilationMinutes": 5 } ] }
    """

    @Test
    fun validDataLoadsUndamaged() {
        val parsed = parseSessions("[${session("a")}, ${session("b")}]")
        assertFalse(parsed.damaged)
        assertEquals(listOf("a", "b"), parsed.sessions.map { it.id })
    }

    @Test
    fun missingOptionalFieldsGetDefaults() {
        val s = parseSessions("[${session("a")}]").sessions.single()
        assertEquals(emptyList<String>(), s.tagIds)
        assertEquals("", s.note)
        assertEquals(100000L - 60 * 1000, s.startTimestamp)
    }

    @Test
    fun legacyEnumDurationsStillRead() {
        val json = """[{ "id": "a", "config": { "small": "FIFTEEN", "medium": "SKIP" },
            "totalSeconds": 1, "timestamp": 1, "phases": [] }]"""
        val config = parseSessions(json).sessions.single().config
        assertEquals(15, config.getDuration("SMALL"))
        assertEquals(PHASE_SKIPPED, config.getDuration("MEDIUM"))
    }

    @Test
    fun badRecordIsDroppedAndOthersKept() {
        val json = """[${session("a")}, { "id": "b", "totalSeconds": "not a number" }, 42, ${session("c")}]"""
        val parsed = parseSessions(json)
        assertTrue(parsed.damaged)
        assertEquals(listOf("a", "c"), parsed.sessions.map { it.id })
    }

    @Test
    fun recordsMissingRequiredFieldsAreDropped() {
        val noId = """{ "config": {}, "phases": [], "totalSeconds": 1, "timestamp": 1 }"""
        val noConfig = """{ "id": "x", "phases": [], "totalSeconds": 1, "timestamp": 1 }"""
        val noPhaseSize = """{ "id": "y", "config": {}, "totalSeconds": 1, "timestamp": 1,
            "phases": [ { "ttdSeconds": 1, "dilationMinutes": 5 } ] }"""
        val parsed = parseSessions("[$noId, $noConfig, $noPhaseSize, ${session("ok")}]")
        assertTrue(parsed.damaged)
        assertEquals(listOf("ok"), parsed.sessions.map { it.id })
    }

    @Test
    fun unparseableJsonIsDamagedNotThrown() {
        val parsed = parseSessions("""[${session("a")}, {"id": """)
        assertTrue(parsed.damaged)
        assertTrue(parsed.sessions.isEmpty())
    }

    @Test
    fun nonArrayIsDamaged() {
        assertTrue(parseSessions("""{ "sessions": [] }""").damaged)
    }

    @Test
    fun emptyAndNullAreNotDamaged() {
        assertFalse(parseSessions("[]").damaged)
        assertFalse(parseSessions("null").damaged)
        assertFalse(parseSessions("").damaged)
    }
}
