package org.kreatrix.pushswirl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Date

class AutoExportTest {

    private fun date(y: Int, mo: Int, d: Int, h: Int = 12, mi: Int = 0, s: Int = 0): Date =
        Calendar.getInstance().apply { clear(); set(y, mo - 1, d, h, mi, s) }.time

    @Test
    fun fileNamesSortByTime() {
        val names = listOf(
            autoExportFileName(date(2026, 12, 20, 9, 5, 7)),
            autoExportFileName(date(2026, 1, 2, 23, 59, 59)),
            autoExportFileName(date(2026, 12, 20, 18, 0, 0))
        )
        assertEquals("pushswirl_auto_2026-12-20_090507.json", names[0])
        assertEquals(listOf(names[1], names[0], names[2]), names.sorted())
    }

    @Test
    fun pruneKeepsNewestOwnFilesAndNothingElse() {
        val own = (1..12).map { autoExportFileName(date(2026, 12, it)) }
        val others = listOf("pushswirl_export_2026-01-01_120000.json", "notes.txt", "pushswirl_auto_x.txt")
        val delete = autoExportFilesToDelete((own + others).shuffled(), keep = 10)
        assertEquals(own.take(2).toSet(), delete.toSet())
    }

    @Test
    fun pruneDeletesNothingUnderLimit() {
        assertTrue(autoExportFilesToDelete(listOf(autoExportFileName(Date())), keep = 10).isEmpty())
    }

    @Test
    fun nextExportTime() {
        val now = 100 * 24 * 3600_000L
        val day = 24 * 3600_000L
        assertEquals(now, nextExportTime(0, AutoExportInterval.WEEKLY, now))            // never exported
        assertEquals(now - day, nextExportTime(now - day, AutoExportInterval.EVERY_CHANGE, now))
        assertEquals(now + 6 * day, nextExportTime(now - day, AutoExportInterval.WEEKLY, now))
        assertEquals(now, nextExportTime(now + day, AutoExportInterval.DAILY, now))      // clock moved back
    }
}
