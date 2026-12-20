package org.kreatrix.pushswirl

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exports written by app versions before custom sizes existed must still import unchanged. */
class OldExportImportTest {

    // Example from FORMAT.md as of app 1.0.4, the first exporting version.
    private val v104Export = """
        {
          "exportDate": "2026-02-07T09:21:48+01:00",
          "appVersion": "1.0.4",
          "totalSessions": 1,
          "sessions": [
            {
              "id": "550e8400-e29b-41d4-a716-446655440000",
              "timestamp": "2026-02-06T18:30:00+01:00",
              "totalSeconds": 1545,
              "phases": [
                { "size": "MEDIUM", "ttdSeconds": 600, "dilationMinutes": 15, "depthCm": 14.5 },
                { "size": "LARGE", "ttdSeconds": 362, "dilationMinutes": 10,
                  "earlyFinishSecondsRemaining": 120, "depthCm": 14.0 }
              ]
            }
          ]
        }
    """.trimIndent()

    // Shape written by 1.12-1.18: tags, notes, pauses, all four standard sizes.
    private val v118Export = """
        {
          "exportDate": "2026-10-28T09:21:48+01:00",
          "appVersion": "1.18",
          "day0Date": "2026-01-01T00:00:00+01:00",
          "tags": [ { "id": "a1b2c3d4-e5f6-7890-abcd-ef1234567890", "name": "Good", "color": "GREEN" } ],
          "sessions": [
            {
              "id": "650e8400-e29b-41d4-a716-446655440000",
              "timestamp": "2026-10-27T18:30:00+01:00",
              "startTimestamp": "2026-10-27T17:50:00+01:00",
              "totalSeconds": 2400,
              "tagIds": ["a1b2c3d4-e5f6-7890-abcd-ef1234567890"],
              "note": "ok",
              "phases": [
                { "size": "SMALL", "ttdSeconds": 30, "dilationMinutes": 5, "pauseSeconds": 2 },
                { "size": "MEDIUM", "ttdSeconds": 60, "dilationMinutes": 10, "pauseSeconds": 2 },
                { "size": "LARGE", "ttdSeconds": 90, "dilationMinutes": 15, "pauseSeconds": 2 },
                { "size": "XL", "ttdSeconds": 120, "dilationMinutes": 30, "pauseSeconds": 2 }
              ]
            }
          ]
        }
    """.trimIndent()

    private val existing = listOf(CustomSize(id = "local-id", name = "Mine", color = SizeColor.TEAL))

    private fun parse(json: String) = Gson().fromJson(json, ExportData::class.java)

    @Test
    fun v104Export_parsesWithStandardSizeIds() {
        val data = parse(v104Export)
        assertNull(data.sizes)
        val phases = data.sessions.single().phases
        assertEquals(listOf(PhaseSize.MEDIUM.id, PhaseSize.LARGE.id), phases.map { it.size })
        assertEquals(120, phases[1].earlyFinishSecondsRemaining)
    }

    @Test
    fun v104Export_rebuildsSameConfigAsBefore() {
        val config = inferConfigFromPhases(parse(v104Export).sessions.single().phases)
        assertEquals(PHASE_SKIPPED, config.small)
        assertEquals(15, config.medium)
        assertEquals(10, config.large)
        assertEquals(PHASE_SKIPPED, config.xl)
        assertNull(config.custom)
        assertTrue(config.recordDepth)
        assertEquals(listOf("MEDIUM", "LARGE"), config.getActivePhases(emptyList()))
    }

    @Test
    fun v118Export_allStandardSizesAndNoCustomOnes() {
        val data = parse(v118Export)
        val config = inferConfigFromPhases(data.sessions.single().phases)
        assertEquals(listOf(5, 10, 15, 30), listOf(config.small, config.medium, config.large, config.xl))
        assertNull(config.custom)
        assertEquals(2, config.pauseSeconds)
        assertEquals(listOf("SMALL", "MEDIUM", "LARGE", "XL"), config.getActivePhases(emptyList()))
    }

    @Test
    fun oldExports_importWithNothingDropped() {
        for (json in listOf(v104Export, v118Export)) {
            val read = readExport(json)!!
            assertEquals(1, read.sessions.size)
            assertEquals(emptyList<String>(), read.dropped)
        }
        assertEquals(1, readExport(v118Export)!!.tags.size)
        assertEquals(PhaseSize.LARGE.id, readExport(v104Export)!!.sessions.single().phases[1].size)
    }

    @Test
    fun oldExports_addNoCustomSizesAndKeepLocalOnes() {
        assertEquals(existing, mergeCustomSizes(existing, parse(v104Export)))
        assertEquals(existing, mergeCustomSizes(existing, parse(v118Export)))
        assertEquals(emptyList<CustomSize>(), mergeCustomSizes(emptyList(), parse(v118Export)))
    }

    @Test
    fun newExport_roundTripsCustomSizeAndKeepsLocalNameOnConflict() {
        val id = "33333333-3333-3333-3333-333333333333"
        val json = """
            { "exportDate": "x", "appVersion": "1.19",
              "sizes": [ { "id": "$id", "name": "Big", "color": "INDIGO" },
                         { "id": "local-id", "name": "Renamed elsewhere", "color": "RED" } ],
              "sessions": [ { "id": "s", "timestamp": "x", "totalSeconds": 1,
                "phases": [ { "size": "$id", "ttdSeconds": 5, "dilationMinutes": 20 } ] } ] }
        """.trimIndent()
        val data = parse(json)
        val merged = mergeCustomSizes(existing, data)
        assertEquals(listOf(existing.single(), CustomSize(id, "Big", SizeColor.INDIGO)), merged)
        assertEquals(mapOf(id to 20), inferConfigFromPhases(data.sessions.single().phases).custom)
    }
}
