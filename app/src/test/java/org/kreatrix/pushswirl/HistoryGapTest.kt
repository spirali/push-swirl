package org.kreatrix.pushswirl

import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryGapTest {

    private val min = 60_000L
    private val hour = 60 * min

    private fun session(id: String, start: Long?, end: Long) = Session(
        id = id, config = SessionConfig(), phases = emptyList(), totalSeconds = 0,
        timestamp = end, startTimestamp = start
    )

    @Test
    fun formatsMinutesHoursAndDays() {
        assertEquals("0m", formatGap(10_000))
        assertEquals("45m", formatGap(45 * min))
        assertEquals("1h 0m", formatGap(hour))
        assertEquals("26h 15m", formatGap(26 * hour + 15 * min))
        assertEquals("35h 59m", formatGap(35 * hour + 59 * min))
        assertEquals("1d 12h", formatGap(36 * hour))
        assertEquals("3d 5h", formatGap(77 * hour + 20 * min))
        assertEquals("4d", formatGap(96 * hour + 10 * min))
    }

    @Test
    fun gapIsFromPreviousEndToStartInRealTimeOrder() {
        val sessions = listOf(
            session("c", start = 50 * hour, end = 51 * hour),
            session("a", start = 0, end = hour),
            session("b", start = 25 * hour, end = 26 * hour),
            session("old", start = null, end = 100 * hour)  // no start: falls back to end time
        )
        val gaps = sessionGaps(sessions)
        assertEquals(null, gaps["a"])
        assertEquals(24 * hour, gaps["b"])
        assertEquals(24 * hour, gaps["c"])
        assertEquals(49 * hour, gaps["old"])
    }
}
