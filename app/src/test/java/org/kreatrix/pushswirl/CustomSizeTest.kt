package org.kreatrix.pushswirl

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CustomSizeTest {

    private val a = "11111111-1111-1111-1111-111111111111"
    private val b = "22222222-2222-2222-2222-222222222222"

    @Test
    fun activePhases_standardFirstThenCustomInGivenOrder() {
        val config = SessionConfig(small = 0, medium = 15, large = 10, xl = 0, custom = mapOf(a to 5, b to 10))
        assertEquals(listOf("MEDIUM", "LARGE", b, a), config.getActivePhases(listOf(b, a)))
    }

    @Test
    fun activePhases_skipsCustomSizesWithoutDuration() {
        val config = SessionConfig(medium = 15, large = 0, custom = mapOf(a to PHASE_SKIPPED))
        assertEquals(listOf("MEDIUM"), config.getActivePhases(listOf(a, b)))
    }

    @Test
    fun configSavedBeforeCustomSizes_readsAsNoCustomPhases() {
        val old = Gson().fromJson("""{"small":0,"medium":15,"large":10,"xl":0,"actionTime":15}""", SessionConfig::class.java)
        assertNull(old.custom)
        assertEquals(PHASE_SKIPPED, old.getDuration(a))
        assertEquals(listOf("MEDIUM", "LARGE"), old.getActivePhases(listOf(a)))
    }

    @Test
    fun phaseDataSavedWithEnumName_keepsStandardSizeId() {
        val phase = Gson().fromJson("""{"size":"XL","ttdSeconds":10,"dilationMinutes":5}""", PhaseData::class.java)
        assertEquals(PhaseSize.XL.id, phase.size)
    }

    @Test
    fun customPhaseTimes_customSizeDefaultsAndUpdates() {
        val times = CustomPhaseTimes()
        assertEquals(DEFAULT_CUSTOM_PHASE_MINUTES, times.forSize(a))
        val updated = times.withSize(a, 200).withSize("SMALL", 7)
        assertEquals(MAX_CUSTOM_PHASE_MINUTES, updated.forSize(a))
        assertEquals(7, updated.small)
        assertEquals(DEFAULT_CUSTOM_PHASE_MINUTES, updated.forSize(b))
    }
}
