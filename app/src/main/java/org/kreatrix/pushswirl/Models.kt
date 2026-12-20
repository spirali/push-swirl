package org.kreatrix.pushswirl

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import java.util.UUID

enum class ThemeMode { AUTO, LIGHT, DARK }

/**
 * Display/entry unit for depth. Depth is always *stored* in centimeters (`PhaseData.depthCm`);
 * this only affects what the user sees and types. All math is done in Double and rounded
 * (never truncated) so values typed with at most [decimals] places read back unchanged.
 */
enum class DepthUnit(val label: String, val unitName: String, val decimals: Int, private val cmPerUnit: Double) {
    CM("cm", "centimeters", 1, 1.0),
    INCH("in", "inches", 2, 2.54);

    fun fromCm(cm: Float): Double = roundToDecimals(cm / cmPerUnit)

    fun toCm(value: Double): Float = (value * cmPerUnit).toFloat()

    /** Text for an input field: rounded, no trailing zeros ("14", "14.5", "5.51"). */
    fun inputText(cm: Float): String =
        java.math.BigDecimal(fromCm(cm)).setScale(decimals, java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()

    /** Text for read-only display, with unit suffix ("14 cm", "14.5 cm", "5.51 in"). */
    fun format(cm: Float): String {
        val v = fromCm(cm)
        val number = if (this == CM && v % 1.0 == 0.0) v.toLong().toString()
                     else String.format(java.util.Locale.US, "%.${decimals}f", v)
        return "$number $label"
    }

    private fun roundToDecimals(v: Double): Double {
        val f = Math.pow(10.0, decimals.toDouble())
        return Math.round(v * f) / f
    }
}

@Persisted
enum class TagColor { RED, ORANGE, GREEN, BLUE }

@Persisted
@Parcelize
data class Tag(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val color: TagColor
) : Parcelable

/**
 * The four built-in phase sizes. A size is identified everywhere (phase data, config, export) by a
 * plain string id: for these the enum name ("SMALL"), for a user-defined [CustomSize] its UUID.
 * [colorArgb] is the size's color in statistics.
 */
enum class PhaseSize(val label: String, val colorArgb: Long) {
    SMALL("Small", 0xFF66BB6A),
    MEDIUM("Medium", 0xFF42A5F5),
    LARGE("Large", 0xFFFFA726),
    XL("XL", 0xFFAB47BC);

    val id: String get() = name

    companion object {
        fun fromId(id: String): PhaseSize? = entries.firstOrNull { it.name == id }
        fun isStandard(id: String): Boolean = fromId(id) != null
    }
}

/**
 * Preset colors for custom sizes in statistics. Chosen to stay distinct from the standard size
 * colors above and readable on both light and dark chart backgrounds.
 */
@Persisted
enum class SizeColor(val argb: Long) {
    RED(0xFFEF5350),
    PINK(0xFFEC407A),
    DEEP_PURPLE(0xFF7E57C2),
    INDIGO(0xFF5C6BC0),
    TEAL(0xFF26A69A),
    LIME(0xFFC0CA33),
    GOLD(0xFFFBC02D),
    DEEP_ORANGE(0xFFFF7043),
    BROWN(0xFF8D6E63),
    BLUE_GREY(0xFF78909C)
}

/**
 * A user-defined phase size. Its [id] is a UUID that never changes, so sessions recorded with
 * it keep matching after a rename and across export/import between devices. Custom sizes run
 * after the standard ones, in the order of the stored list.
 */
@Persisted
data class CustomSize(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val color: SizeColor
)

/** Display data of any size, standard or custom, resolved from its id. */
data class SizeInfo(
    val id: String,
    val label: String,
    val colorArgb: Long,
    val isCustom: Boolean
)

/** Phase durations are plain minute counts; 0 means the phase is skipped. */
const val PHASE_SKIPPED = 0

/** Custom phase times are limited to two digits so the selector chips stay narrow. */
const val MIN_CUSTOM_PHASE_MINUTES = 1
const val MAX_CUSTOM_PHASE_MINUTES = 99
const val DEFAULT_CUSTOM_PHASE_MINUTES = 30

/**
 * User-configurable "custom" duration offered per phase size in the New Session selector,
 * alongside the fixed 5/10/15 options.
 */
data class CustomPhaseTimes(
    val small: Int = DEFAULT_CUSTOM_PHASE_MINUTES,
    val medium: Int = DEFAULT_CUSTOM_PHASE_MINUTES,
    val large: Int = DEFAULT_CUSTOM_PHASE_MINUTES,
    val xl: Int = DEFAULT_CUSTOM_PHASE_MINUTES,
    // Custom time of each user-defined size, by size id; a missing entry means the default.
    val custom: Map<String, Int> = emptyMap()
) {
    fun forSize(sizeId: String): Int = when (PhaseSize.fromId(sizeId)) {
        PhaseSize.SMALL -> small
        PhaseSize.MEDIUM -> medium
        PhaseSize.LARGE -> large
        PhaseSize.XL -> xl
        null -> custom[sizeId] ?: DEFAULT_CUSTOM_PHASE_MINUTES
    }

    fun withSize(sizeId: String, minutes: Int): CustomPhaseTimes {
        val m = minutes.coerceIn(MIN_CUSTOM_PHASE_MINUTES, MAX_CUSTOM_PHASE_MINUTES)
        return when (PhaseSize.fromId(sizeId)) {
            PhaseSize.SMALL -> copy(small = m)
            PhaseSize.MEDIUM -> copy(medium = m)
            PhaseSize.LARGE -> copy(large = m)
            PhaseSize.XL -> copy(xl = m)
            null -> copy(custom = custom + (sizeId to m))
        }
    }
}

/** How long before a planned session the optional reminder notification fires. */
const val DEFAULT_REMINDER_MINUTES = 15
const val MIN_REMINDER_MINUTES = 1
const val MAX_REMINDER_MINUTES = 600

enum class DilationAction {
    PUSH, SWIRL
}

@Persisted
@Parcelize
data class SessionConfig(
    // Phase durations in minutes; PHASE_SKIPPED (0) means the phase is not part of the session.
    val small: Int = PHASE_SKIPPED,
    val medium: Int = 15,
    val large: Int = 10,
    val xl: Int = PHASE_SKIPPED,
    val actionTime: Int = 15,
    val recordDepth: Boolean = false,
    val addTagsNoteAtEnd: Boolean = false,
    val blindedTtdTimer: Boolean = false,
    // Rest inserted after each push/swirl switch, in seconds. 0 = no pause.
    val pauseSeconds: Int = 0,
    // Durations of custom sizes in minutes, by size id. Nullable for configs saved before custom
    // sizes existed; a missing entry means the phase is skipped.
    val custom: Map<String, Int>? = null
) : Parcelable {
    /** Duration of the size [sizeId] in minutes, or [PHASE_SKIPPED] when the phase is skipped. */
    fun getDuration(sizeId: String): Int {
        return when (PhaseSize.fromId(sizeId)) {
            PhaseSize.SMALL -> small
            PhaseSize.MEDIUM -> medium
            PhaseSize.LARGE -> large
            PhaseSize.XL -> xl
            null -> custom?.get(sizeId) ?: PHASE_SKIPPED
        }
    }

    /**
     * Size ids of the phases this session runs, in order: the standard sizes first, then the
     * custom sizes in [customOrder] (the user's order from Settings).
     */
    fun getActivePhases(customOrder: List<String>): List<String> {
        val standard = PhaseSize.entries.map { it.id }.filter { getDuration(it) != PHASE_SKIPPED }
        return standard + customOrder.filter { getDuration(it) != PHASE_SKIPPED }
    }
}

@Persisted
@Parcelize
data class PhaseData(
    // Size id: a PhaseSize name ("SMALL", ...) or a CustomSize UUID
    val size: String,
    val ttdSeconds: Long,
    val dilationMinutes: Int,
    // Nullable for backward compatibility with old sessions that predate action time config
    val actionTime: Int? = null,
    // Nullable for backward compatibility with old logs
    // If not null, the phase was finished early at this many seconds remaining
    val earlyFinishSecondsRemaining: Int? = null,
    // Nullable when depth recording is disabled or for backward compatibility
    // Depth in centimeters
    val depthCm: Float? = null,
    // Inter-action pause (seconds) used during this phase; null for older records / when disabled
    val pauseSeconds: Int? = null
) : Parcelable {
    // Helper to check if phase was finished early
    val wasFinishedEarly: Boolean
        get() = earlyFinishSecondsRemaining != null && earlyFinishSecondsRemaining > 0

    // Actual dilation time in seconds (planned minus remaining if early finish)
    val actualDilationSeconds: Int
        get() = if (earlyFinishSecondsRemaining != null) {
            (dilationMinutes * 60) - earlyFinishSecondsRemaining
        } else {
            dilationMinutes * 60
        }
}

@Persisted
@Parcelize
data class Session(
    val id: String = UUID.randomUUID().toString(),
    val config: SessionConfig,
    val phases: List<PhaseData>,
    val totalSeconds: Long,
    val timestamp: Long = System.currentTimeMillis(),
    val tagIds: List<String> = emptyList(),
    val note: String = "",
    // Start time of the session; null for records saved before this field existed
    val startTimestamp: Long? = null
) : Parcelable

data class SessionStats(
    // Average TTD in seconds per size id; sizes with no recorded phase are absent.
    val ttdBySize: Map<String, Double>,
    val sessionLength: Double,
    val totalSessions: Int,
    val avgTimeBetweenSessions: Double  // in seconds; 0 if fewer than 2 sessions
)


@Persisted
data class Milestone(
    val date: Long,
    val comment: String = ""
)

enum class SoundMode { OFF, SYSTEM, MANUAL }
enum class VibrationMode { OFF, SYSTEM, MANUAL }

data class NotificationSettings(
    val soundMode: SoundMode = SoundMode.SYSTEM,
    val vibrationMode: VibrationMode = VibrationMode.SYSTEM,
    val volumeLevel: Float = 0.5f,
    val vibrationAmplitude: Float = 1.0f,
    val switchBeepsEnabled: Boolean = true,
    val phaseFanfareEnabled: Boolean = true,
    val sessionEndEnabled: Boolean = true,
    // Play the end-of-phase sound before the end-of-session sound when the last phase ends.
    val lastPhaseEndEnabled: Boolean = false,
    // Custom sound URIs (content:// from the file picker); null = use the built-in default.
    val pushSoundUri: String? = null,
    val swirlSoundUri: String? = null,
    val phaseEndSoundUri: String? = null,
    val sessionEndSoundUri: String? = null,
    val pauseSoundUri: String? = null
) {
    val soundEnabled: Boolean get() = soundMode != SoundMode.OFF
    val vibrationEnabled: Boolean get() = vibrationMode != VibrationMode.OFF
}

@Persisted
data class ActiveSessionSnapshot(
    val sessionId: String,
    val sessionConfig: SessionConfig,
    val completedPhases: List<PhaseData>,
    val currentPhaseIndex: Int,
    val stateType: String,            // "TTD", "DEPTH_INPUT", "DILATION"
    val currentPhaseSize: String,     // size id
    val sessionStartWallClock: Long,  // System.currentTimeMillis() at session start
    val saveWallClock: Long,          // System.currentTimeMillis() when snapshot was saved
    val ttdElapsedMs: Long,           // total accumulated TTD ms at save time
    val ttdRunning: Boolean,
    val lastTtdSeconds: Long,
    val dilationTotalSeconds: Int,
    val dilationElapsedMs: Long,      // total elapsed dilation ms at save time
    val dilationPaused: Boolean,
    val earlyFinishSecondsRemaining: Int?,
    val currentPhaseDepth: Float?,
    val sessionEndWallClock: Long = 0L, // set only for DEPTH_INPUT state
    // Size ids of the session's phases in run order; null for snapshots saved before custom
    // sizes existed (then derived from the config). Kept so reordering custom sizes in Settings
    // cannot shift the phases of an interrupted session.
    val activePhases: List<String>? = null
)
