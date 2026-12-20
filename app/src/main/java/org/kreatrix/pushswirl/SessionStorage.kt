package org.kreatrix.pushswirl

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.util.AtomicFile
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.TypeAdapter
import com.google.gson.TypeAdapterFactory
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.*

class SessionStorage(private val context: Context) {
    companion object {
        private const val TAG = "SessionStorage"
        private const val SESSIONS_FILE = "sessions.json"
        private const val LEGACY_SESSIONS_KEY = "sessions"
        /** Prefs file of the active-session snapshot; excluded from backup (see res/xml/data_extraction_rules.xml). */
        private const val SNAPSHOT_PREFS = "pushswirl_active_session"
        private const val SNAPSHOT_KEY = "active_session_snapshot"
        /** One lock for every SessionStorage instance: the ViewModel, widget and reminder share the file. */
        private val sessionsLock = Any()
    }

    private val prefs = context.getSharedPreferences("pushswirl_prefs", Context.MODE_PRIVATE)
    private val gson = GsonBuilder()
        .registerTypeAdapterFactory(LegacyPhaseDurationAdapterFactory)
        .create()
    private val prettyGson = GsonBuilder()
        .registerTypeAdapterFactory(LegacyPhaseDurationAdapterFactory)
        .setPrettyPrinting()
        .create()

    private fun getAppVersion(): String {
        return try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            packageInfo.versionName ?: "unknown"
        } catch (e: PackageManager.NameNotFoundException) {
            "unknown"
        }
    }

    // ============================================================================
    // SESSIONS - kept in their own file (not in prefs), so writing a setting does not rewrite
    // the whole history and saving a session does not rewrite every setting.
    // ============================================================================

    private val sessionsFile = AtomicFile(File(context.filesDir, SESSIONS_FILE))

    fun saveSessions(sessions: List<Session>) = synchronized(sessionsLock) {
        migrateLegacySessions()
        writeSessionsFile(gson.toJson(sessions))
        AutoExport.markChanged(context)
    }

    /**
     * All recorded sessions. Never throws on bad data: records that cannot be read are dropped,
     * and the file as it was is first copied aside (sessions-damaged-<time>.json) so nothing is
     * lost for good, then rewritten with the readable records so it is clean from then on.
     */
    fun loadSessions(): List<Session> = synchronized(sessionsLock) {
        migrateLegacySessions()
        val json = readSessionsFile() ?: return emptyList()
        val parsed = parseSessions(json)
        if (parsed.damaged) {
            val copy = File(context.filesDir, "sessions-damaged-${System.currentTimeMillis()}.json")
            try {
                copy.writeText(json)
                Log.w(TAG, "Unreadable session data copied to ${copy.name}; kept ${parsed.sessions.size} sessions")
                writeSessionsFile(gson.toJson(parsed.sessions))
            } catch (e: IOException) {
                // Could not keep a copy: leave the file untouched rather than lose its records.
                Log.e(TAG, "Could not preserve unreadable session data", e)
            }
        }
        return parsed.sessions
    }

    /**
     * Sessions used to be a single JSON string in prefs. Moves it into the sessions file once,
     * unparsed, so even data this version cannot read is carried over and handled by loadSessions().
     */
    private fun migrateLegacySessions() {
        val legacy = prefs.getString(LEGACY_SESSIONS_KEY, null) ?: return
        // If the file exists, an earlier move got as far as writing it: only the cleanup is left.
        if (!sessionsFile.baseFile.exists() && !writeSessionsFile(legacy)) return
        prefs.edit().remove(LEGACY_SESSIONS_KEY).apply()
    }

    /** Null when there is no sessions file yet. Other read errors propagate rather than look like "no sessions". */
    private fun readSessionsFile(): String? =
        try {
            sessionsFile.readFully().toString(Charsets.UTF_8)
        } catch (e: FileNotFoundException) {
            null
        }

    /** Replaces the file in one step: a write cut off part-way leaves the previous version intact. */
    private fun writeSessionsFile(json: String): Boolean {
        var out: FileOutputStream? = null
        return try {
            out = sessionsFile.startWrite()
            out.write(json.toByteArray(Charsets.UTF_8))
            sessionsFile.finishWrite(out)
            true
        } catch (e: IOException) {
            out?.let { sessionsFile.failWrite(it) }
            Log.e(TAG, "Could not save sessions", e)
            false
        }
    }

    fun addSession(session: Session) {
        val sessions = loadSessions().toMutableList()
        sessions.add(0, session)
        saveSessions(sessions)
    }

    fun saveOrUpdateSession(session: Session) {
        val sessions = loadSessions().toMutableList()
        val idx = sessions.indexOfFirst { it.id == session.id }
        if (idx >= 0) sessions[idx] = session else sessions.add(0, session)
        saveSessions(sessions)
    }

    fun deleteSession(sessionId: String) {
        val sessions = loadSessions().filter { it.id != sessionId }
        saveSessions(sessions)
    }

    fun deleteAllSessions() {
        saveSessions(emptyList())
    }

    fun getLastSessionConfig(): SessionConfig? {
        return loadSessions().firstOrNull()?.config
    }

    fun saveNotificationSettings(settings: NotificationSettings) {
        prefs.edit()
            .putString("notification_sound_mode", settings.soundMode.name)
            .putString("notification_vibration_mode", settings.vibrationMode.name)
            .putFloat("notification_volume", settings.volumeLevel)
            .putFloat("notification_vibration_amplitude", settings.vibrationAmplitude)
            .putBoolean("sound_switch_beeps_enabled", settings.switchBeepsEnabled)
            .putBoolean("sound_phase_fanfare_enabled", settings.phaseFanfareEnabled)
            .putBoolean("sound_session_end_enabled", settings.sessionEndEnabled)
            .putBoolean("sound_last_phase_end_enabled", settings.lastPhaseEndEnabled)
            .putString("sound_uri_push", settings.pushSoundUri)
            .putString("sound_uri_swirl", settings.swirlSoundUri)
            .putString("sound_uri_phase_end", settings.phaseEndSoundUri)
            .putString("sound_uri_session_end", settings.sessionEndSoundUri)
            .putString("sound_uri_pause", settings.pauseSoundUri)
            .apply()
    }

    fun loadNotificationSettings(): NotificationSettings {
        val soundModeStr = prefs.getString("notification_sound_mode", null)
        val vibModeStr = prefs.getString("notification_vibration_mode", null)
        val soundMode = if (soundModeStr != null) SoundMode.valueOf(soundModeStr)
                        else if (prefs.getBoolean("notification_sound", true)) SoundMode.SYSTEM else SoundMode.OFF
        val vibMode = if (vibModeStr != null) VibrationMode.valueOf(vibModeStr)
                      else if (prefs.getBoolean("notification_vibration", true)) VibrationMode.SYSTEM else VibrationMode.OFF
        return NotificationSettings(
            soundMode = soundMode,
            vibrationMode = vibMode,
            volumeLevel = prefs.getFloat("notification_volume", 0.5f),
            vibrationAmplitude = prefs.getFloat("notification_vibration_amplitude", 1.0f),
            switchBeepsEnabled = prefs.getBoolean("sound_switch_beeps_enabled", true),
            phaseFanfareEnabled = prefs.getBoolean("sound_phase_fanfare_enabled", true),
            sessionEndEnabled = prefs.getBoolean("sound_session_end_enabled", true),
            lastPhaseEndEnabled = prefs.getBoolean("sound_last_phase_end_enabled", false),
            pushSoundUri = prefs.getString("sound_uri_push", null),
            swirlSoundUri = prefs.getString("sound_uri_swirl", null),
            phaseEndSoundUri = prefs.getString("sound_uri_phase_end", null),
            sessionEndSoundUri = prefs.getString("sound_uri_session_end", null),
            pauseSoundUri = prefs.getString("sound_uri_pause", null)
        )
    }

    fun saveKeepScreenOn(enabled: Boolean) {
        prefs.edit().putBoolean("keep_screen_on", enabled).apply()
    }

    fun loadKeepScreenOn(): Boolean {
        return prefs.getBoolean("keep_screen_on", true)
    }

    fun saveWakeLockEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("wake_lock_enabled", enabled).apply()
    }

    fun loadWakeLockEnabled(): Boolean {
        return prefs.getBoolean("wake_lock_enabled", true)
    }

    fun savePipEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("pip_enabled", enabled).apply()
    }

    fun loadPipEnabled(): Boolean {
        return prefs.getBoolean("pip_enabled", true)
    }

    fun saveCustomPhaseTimes(times: CustomPhaseTimes) {
        prefs.edit()
            .putInt("custom_phase_time_small", times.small)
            .putInt("custom_phase_time_medium", times.medium)
            .putInt("custom_phase_time_large", times.large)
            .putInt("custom_phase_time_xl", times.xl)
            .putString("custom_phase_time_custom", gson.toJson(times.custom))
            .apply()
    }

    fun loadCustomPhaseTimes(): CustomPhaseTimes {
        fun read(key: String) = prefs.getInt(key, DEFAULT_CUSTOM_PHASE_MINUTES)
            .coerceIn(MIN_CUSTOM_PHASE_MINUTES, MAX_CUSTOM_PHASE_MINUTES)
        return CustomPhaseTimes(
            small = read("custom_phase_time_small"),
            medium = read("custom_phase_time_medium"),
            large = read("custom_phase_time_large"),
            xl = read("custom_phase_time_xl"),
            custom = loadCustomSizeTimes()
        )
    }

    private fun loadCustomSizeTimes(): Map<String, Int> {
        val json = prefs.getString("custom_phase_time_custom", null) ?: return emptyMap()
        return try {
            val type = object : TypeToken<Map<String, Int>>() {}.type
            val raw: Map<String, Int>? = gson.fromJson(json, type)
            raw.orEmpty().mapValues { (_, m) -> m.coerceIn(MIN_CUSTOM_PHASE_MINUTES, MAX_CUSTOM_PHASE_MINUTES) }
        } catch (e: Exception) { emptyMap() }
    }

    /** Ids of the standard sizes hidden from the New Session screen. */
    fun saveHiddenStandardSizes(ids: Set<String>) {
        prefs.edit().putStringSet("hidden_standard_sizes", ids).apply()
    }

    fun loadHiddenStandardSizes(): Set<String> =
        prefs.getStringSet("hidden_standard_sizes", null)?.toSet().orEmpty()

    /** User-defined sizes, in phase order. */
    fun saveCustomSizes(sizes: List<CustomSize>) {
        prefs.edit().putString("custom_sizes", gson.toJson(sizes)).apply()
        AutoExport.markChanged(context)
    }

    @Suppress("SENSELESS_COMPARISON")
    fun loadCustomSizes(): List<CustomSize> {
        val json = prefs.getString("custom_sizes", null) ?: return emptyList()
        return try {
            val raw: List<CustomSize> =
                gson.fromJson(json, object : TypeToken<List<CustomSize>>() {}.type) ?: emptyList()
            // Gson leaves an unknown enum value null even on a non-null Kotlin type.
            raw.filter { it.id != null }.map { if (it.color == null) it.copy(color = SizeColor.BLUE_GREY) else it }
        } catch (e: Exception) { emptyList() }
    }

    // ============================================================================
    // ACTIVE-SESSION SNAPSHOT - its own prefs file, so backup rules can leave it out: restoring
    // a backup must never offer to resume a session that was running on another device or weeks ago.
    // ============================================================================

    private val snapshotPrefs = context.getSharedPreferences(SNAPSHOT_PREFS, Context.MODE_PRIVATE)

    fun saveActiveSessionSnapshot(snapshot: ActiveSessionSnapshot) {
        snapshotPrefs.edit().putString(SNAPSHOT_KEY, gson.toJson(snapshot)).apply()
        dropLegacySnapshot()
    }

    fun loadActiveSessionSnapshot(): ActiveSessionSnapshot? {
        migrateLegacySnapshot()
        val json = snapshotPrefs.getString(SNAPSHOT_KEY, null) ?: return null
        return try {
            gson.fromJson(json, ActiveSessionSnapshot::class.java)
        } catch (e: Exception) {
            null
        }
    }

    fun clearActiveSessionSnapshot() {
        snapshotPrefs.edit().remove(SNAPSHOT_KEY).apply()
        dropLegacySnapshot()
    }

    /** Versions up to 1.18 kept the snapshot in the main prefs; moves an interrupted one over. */
    private fun migrateLegacySnapshot() {
        val legacy = prefs.getString(SNAPSHOT_KEY, null) ?: return
        if (!snapshotPrefs.contains(SNAPSHOT_KEY)) snapshotPrefs.edit().putString(SNAPSHOT_KEY, legacy).apply()
        dropLegacySnapshot()
    }

    private fun dropLegacySnapshot() {
        if (prefs.contains(SNAPSHOT_KEY)) prefs.edit().remove(SNAPSHOT_KEY).apply()
    }

    fun saveThemeMode(mode: ThemeMode) {
        prefs.edit().putString("theme_mode", mode.name).apply()
    }

    fun loadThemeMode(): ThemeMode {
        val name = prefs.getString("theme_mode", ThemeMode.AUTO.name) ?: ThemeMode.AUTO.name
        return ThemeMode.valueOf(name)
    }

    fun saveDepthUnit(unit: DepthUnit) {
        prefs.edit().putString("depth_unit", unit.name).apply()
    }

    fun loadDepthUnit(): DepthUnit {
        val name = prefs.getString("depth_unit", null)
        return DepthUnit.entries.firstOrNull { it.name == name } ?: DepthUnit.CM
    }

    fun saveCountdownEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("countdown_enabled", enabled).apply()
    }

    fun loadCountdownEnabled(): Boolean {
        return prefs.getBoolean("countdown_enabled", false)
    }

    fun saveCountdownIntervalMinutes(minutes: Int) {
        prefs.edit().putInt("countdown_interval_minutes", minutes).apply()
    }

    fun loadCountdownIntervalMinutes(): Int {
        return prefs.getInt("countdown_interval_minutes", 8 * 60)
    }

    fun saveReminderEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("reminder_enabled", enabled).apply()
    }

    fun loadReminderEnabled(): Boolean {
        return prefs.getBoolean("reminder_enabled", false)
    }

    fun saveReminderMinutesBefore(minutes: Int) {
        prefs.edit().putInt("reminder_minutes_before", minutes).apply()
    }

    fun loadReminderMinutesBefore(): Int {
        return prefs.getInt("reminder_minutes_before", DEFAULT_REMINDER_MINUTES)
            .coerceIn(MIN_REMINDER_MINUTES, MAX_REMINDER_MINUTES)
    }

    fun saveMilestones(milestones: List<Milestone>) {
        prefs.edit().putString("milestones", gson.toJson(milestones)).apply()
        AutoExport.markChanged(context)
    }

    fun loadMilestones(): List<Milestone> {
        val json = prefs.getString("milestones", null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<Milestone>>() {}.type
            gson.fromJson(json, type)
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveDay0Date(epochMillis: Long?) {
        if (epochMillis != null) {
            prefs.edit().putLong("day0_date", epochMillis).apply()
        } else {
            prefs.edit().remove("day0_date").apply()
        }
        AutoExport.markChanged(context)
    }

    fun loadDay0Date(): Long? {
        val v = prefs.getLong("day0_date", -1L)
        return if (v == -1L) null else v
    }

    fun saveTags(tags: List<Tag>) {
        prefs.edit().putString("tags", gson.toJson(tags)).apply()
        AutoExport.markChanged(context)
    }

    fun loadTags(): List<Tag> {
        val json = prefs.getString("tags", null)
        return if (json != null) {
            try {
                gson.fromJson(json, object : TypeToken<List<Tag>>() {}.type) ?: emptyList()
            } catch (e: Exception) { emptyList() }
        } else {
            val defaults = listOf(
                Tag(name = "Pain",        color = TagColor.RED),
                Tag(name = "Disruption",  color = TagColor.ORANGE),
                Tag(name = "Good",        color = TagColor.GREEN),
                Tag(name = "Painkillers", color = TagColor.BLUE)
            )
            saveTags(defaults)
            defaults
        }
    }

    fun saveStatsFilter(days: Int?, excludedKeys: Set<Long?>, tagIds: Set<String>) {
        prefs.edit()
            .putInt("stats_filter_days", days ?: -1)
            .putString("stats_excluded_period_keys", gson.toJson(excludedKeys.toList()))
            .putString("stats_filter_tag_ids", gson.toJson(tagIds.toList()))
            .apply()
    }

    data class StatsFilter(val days: Int?, val excludedPeriodKeys: Set<Long?>, val tagIds: Set<String>)

    fun loadStatsFilter(): StatsFilter {
        val days = prefs.getInt("stats_filter_days", 14).let { if (it == -1) null else it }
        val keysJson = prefs.getString("stats_excluded_period_keys", null)
        val keys: Set<Long?> = if (keysJson != null) {
            try {
                val type = object : TypeToken<List<Long?>>() {}.type
                val list: List<Long?> = gson.fromJson(keysJson, type)
                list.toSet()
            } catch (e: Exception) { emptySet() }
        } else emptySet()
        val tagIdsJson = prefs.getString("stats_filter_tag_ids", null)
        val tagIds: Set<String> = if (tagIdsJson != null) {
            try {
                val type = object : TypeToken<List<String>>() {}.type
                val list: List<String> = gson.fromJson(tagIdsJson, type)
                list.toSet()
            } catch (e: Exception) { emptySet() }
        } else emptySet()
        return StatsFilter(days, keys, tagIds)
    }

    fun getLastDepthForSize(size: String): Float {
        // Get the last recorded depth from sessions that have depth recorded
        val sessions = loadSessions()
        val lastPhaseWithDepth = sessions
            .flatMap { it.phases }
            .filter { it.size == size && (it.depthCm ?: 0f) > 0f }
            .firstOrNull()

        return lastPhaseWithDepth?.depthCm ?: 14f
    }

    fun calculateStats(intervalDays: Int? = null): SessionStats {
        val allSessions = loadSessions()
        val sessions = if (intervalDays != null) {
            val cutoff = System.currentTimeMillis() - intervalDays * 24L * 60 * 60 * 1000
            allSessions.filter { it.timestamp >= cutoff }
        } else allSessions
        return calculateStatsFromSessions(sessions)
    }

    fun calculateStatsFromSessions(sessions: List<Session>): SessionStats {
        if (sessions.isEmpty()) return SessionStats(emptyMap(), 0.0, 0, 0.0)

        val ttdBySize = sessions.flatMap { it.phases }
            .groupBy({ it.size }, { it.ttdSeconds.toDouble() })
            .mapValues { (_, ttds) -> calculateSimpleAverage(ttds) }

        val avgTimeBetweenSessions = if (sessions.size < 2) 0.0 else {
            val sorted = sessions.sortedBy { it.timestamp }
            val gaps = sorted.zipWithNext { a, b -> (b.timestamp - a.timestamp).toDouble() / 1000.0 }
            gaps.average()
        }

        return SessionStats(
            totalSessions = sessions.size,
            ttdBySize = ttdBySize,
            sessionLength = calculateSimpleAverage(sessions.map { it.totalSeconds.toDouble() }),
            avgTimeBetweenSessions = avgTimeBetweenSessions
        )
    }

    fun exportSessionsToJson(): String {
        val sessions = loadSessions()

        // ISO format for timestamps
        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault())

        // Create export data with metadata
        val exportData = ExportData(
            exportDate = isoFormat.format(Date()),
            appVersion = getAppVersion(),
            day0Date = loadDay0Date()?.let { isoFormat.format(Date(it)) },
            milestones = loadMilestones().map { MilestoneExport(isoFormat.format(Date(it.date)), it.comment) },
            tags = loadTags().map { TagExport(it.id, it.name, it.color.name) },
            sizes = loadCustomSizes().map { SizeExport(it.id, it.name, it.color.name) }.ifEmpty { null },
            sessions = sessions.map { it.toExport() }
        )

        return prettyGson.toJson(exportData)
    }

    /**
     * Export all sessions to a JSON file and return the Uri for sharing.
     * Returns null if there are no sessions to export.
     */
    fun exportSessionsToFile(): Uri? {
        val json = exportSessionsToJson();

        // Create filename with timestamp
        val dateFormat = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.getDefault())
        val timestamp = dateFormat.format(Date())
        val filename = "pushswirl_export_$timestamp.json"

        // Write to cache directory
        val exportDir = File(context.cacheDir, "exports")
        exportDir.mkdirs()
        val exportFile = File(exportDir, filename)
        exportFile.writeText(json)

        // Return Uri via FileProvider
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            exportFile
        )
    }

    /**
     * Export all sessions and save to Downloads folder.
     * Returns an ExportResult indicating success or failure.
     */
    fun saveExportToDownloads(): ExportResult {
        val json = exportSessionsToJson();
        return try {
            // Create filename with timestamp
            val dateFormat = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.getDefault())
            val timestamp = dateFormat.format(Date())
            val filename = "pushswirl_export_$timestamp.json"

            // For Android Q (API 29) and above, use MediaStore
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val contentValues = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, filename)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/json")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                }

                val resolver = context.contentResolver
                val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)

                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { outputStream ->
                        outputStream.write(json.toByteArray())
                    }
                    ExportResult.Success(filename)
                } else {
                    ExportResult.Error("Could not create file")
                }
            } else {
                // For older Android versions, write directly to Downloads
                val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
                downloadsDir.mkdirs()
                val exportFile = File(downloadsDir, filename)
                exportFile.writeText(json)
                ExportResult.Success(filename)
            }
        } catch (e: Exception) {
            ExportResult.Error("Export failed: ${e.message}")
        }
    }

    /**
     * Import sessions from a JSON file.
     * Returns an ImportResult indicating success or failure.
     */
    fun importSessionsFromUri(uri: Uri): ImportResult {
        return try {
            val inputStream: InputStream? = context.contentResolver.openInputStream(uri)
            val json = inputStream?.bufferedReader()?.use { it.readText() }
                ?: return ImportResult.Error("Could not read file")

            val export = readExport(json) ?: return ImportResult.Error("Invalid file format")
            if (export.sessions.isEmpty()) {
                return ImportResult.Error(
                    if (export.dropped.isEmpty()) "No sessions found in file"
                    else "None of the sessions in the file could be read"
                )
            }

            val currentSessions = loadSessions().toMutableList()
            val existingIds = currentSessions.map { it.id }.toHashSet()
            var importedCount = 0
            var skippedCount = 0
            for (session in export.sessions) {
                if (existingIds.add(session.id)) {
                    currentSessions.add(session)
                    importedCount++
                } else {
                    skippedCount++
                }
            }

            // Sort by timestamp (newest first) and save
            currentSessions.sortByDescending { it.timestamp }
            saveSessions(currentSessions)

            export.day0Date?.let { saveDay0Date(it) }
            // An export carries the full milestone list, so it replaces the local one.
            export.milestones?.let { saveMilestones(it.sortedBy { m -> m.date }) }

            // Merge imported tags — add any tag whose UUID is not already in local storage
            val localTags = loadTags()
            val localTagIds = localTags.map { it.id }.toHashSet()
            val newTags = export.tags.filter { localTagIds.add(it.id) }
            if (newTags.isNotEmpty()) saveTags(localTags + newTags)

            mergeImportedSizes(export.sizeData)

            ImportResult.Success(importedCount, skippedCount, export.dropped)
        } catch (e: Exception) {
            ImportResult.Error("Import failed: ${e.message}")
        }
    }

    /**
     * Import sessions from a Butterfly app CSV export.
     *
     * Column mapping:
     *   Insertion Duration (s)       → TTD for Medium phase; Large TTD is always 0
     *   Dynamic Medium Duration (s)  → Medium dilation length (rounded to nearest 5/10/15/30 min)
     *   Dynamic Large Duration (s)   → Large dilation length (rounded to nearest 5/10/15/30 min)
     *   Static Duration (s)          → fallback when Dynamic columns are empty; split equally
     *   Final Depth                  → depthCm on the Large phase
     *
     * Each row gets a stable UUID derived from its Date+StartTime so re-importing the same
     * file never creates duplicates.
     */
    fun importFromButterflyUri(uri: Uri): ImportResult {
        return try {
            val lines = context.contentResolver.openInputStream(uri)
                ?.bufferedReader()?.use { it.readLines() }
                ?: return ImportResult.Error("Could not read file")

            if (lines.size < 2) return ImportResult.Error("Empty or invalid CSV")

            val currentSessions = loadSessions().toMutableList()
            val existingIds = currentSessions.map { it.id }.toHashSet()
            var importedCount = 0
            var skippedCount = 0
            var unreadableCount = 0

            val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

            for (line in lines.drop(1)) {
                if (line.isBlank()) continue
                val f = line.split(",").map { it.trim() }
                if (f.size < 5) { unreadableCount++; continue }

                val dateStr      = f.getOrElse(0) { "" }
                val startTimeStr = f.getOrElse(1) { "" }
                val endTimeStr   = f.getOrElse(2) { "" }
                // f[3] = Type — ignored
                val insertionSec  = f.getOrElse(4) { "" }.toLongOrNull() ?: 0L
                val staticSec     = f.getOrElse(5) { "" }.toIntOrNull()
                val dynMediumSec  = f.getOrElse(6) { "" }.toIntOrNull()
                val dynLargeSec   = f.getOrElse(7) { "" }.toIntOrNull()
                // Butterfly writes 0 when no depth was recorded
                val finalDepth    = f.getOrElse(8) { "" }.toFloatOrNull()?.takeIf { it > 0f }

                // Stable duplicate-proof ID
                val id = UUID.nameUUIDFromBytes("butterfly:${dateStr}T${startTimeStr}".toByteArray()).toString()
                if (id in existingIds) { skippedCount++; continue }

                val timestamp = try {
                    dateFmt.parse("$dateStr $startTimeStr")?.time
                } catch (_: Exception) { null }
                if (timestamp == null) { unreadableCount++; continue }

                val startSec = butterflyTimeToSeconds(startTimeStr)
                val endSec   = butterflyTimeToSeconds(endTimeStr)
                val totalSec = if (endSec >= startSec) (endSec - startSec).toLong()
                               else (endSec + 86400 - startSec).toLong()

                // Determine per-phase durations in seconds
                val (mediumDurSec, largeDurSec) = when {
                    dynMediumSec != null || dynLargeSec != null ->
                        Pair(dynMediumSec ?: 0, dynLargeSec ?: 0)
                    staticSec != null ->
                        Pair(staticSec / 2, staticSec / 2)
                    else -> { unreadableCount++; continue }
                }

                val phases = mutableListOf<PhaseData>()
                if (mediumDurSec > 0) {
                    phases += PhaseData(
                        size = PhaseSize.MEDIUM.id,
                        ttdSeconds = insertionSec,
                        dilationMinutes = phaseMinutesFromSeconds(mediumDurSec)
                    )
                }
                if (largeDurSec > 0) {
                    phases += PhaseData(
                        size = PhaseSize.LARGE.id,
                        ttdSeconds = 0L,
                        dilationMinutes = phaseMinutesFromSeconds(largeDurSec),
                        depthCm = finalDepth
                    )
                }
                if (phases.isEmpty()) { unreadableCount++; continue }

                val session = Session(
                    id = id,
                    config = inferConfigFromPhases(phases),
                    phases = phases,
                    totalSeconds = totalSec,
                    timestamp = timestamp,
                    startTimestamp = timestamp
                )
                currentSessions += session
                existingIds += id
                importedCount++
            }

            currentSessions.sortByDescending { it.timestamp }
            saveSessions(currentSessions)

            ImportResult.Success(
                importedCount, skippedCount,
                listOfNotNull(countOf(unreadableCount, "row").takeIf { unreadableCount > 0 })
            )
        } catch (e: Exception) {
            ImportResult.Error("Import failed: ${e.message}")
        }
    }

    private fun mergeImportedSizes(exportData: ExportData) {
        val local = loadCustomSizes()
        val merged = mergeCustomSizes(local, exportData)
        if (merged.size != local.size) saveCustomSizes(merged)
    }

    private fun butterflyTimeToSeconds(time: String): Int {
        val parts = time.split(":")
        return (parts.getOrNull(0)?.toIntOrNull() ?: 0) * 3600 +
               (parts.getOrNull(1)?.toIntOrNull() ?: 0) * 60 +
               (parts.getOrNull(2)?.toIntOrNull() ?: 0)
    }

    /** Butterfly logs record phase length in seconds; we keep whole minutes. */
    private fun phaseMinutesFromSeconds(seconds: Int): Int =
        kotlin.math.round(seconds / 60.0).toInt().coerceAtLeast(1)

}

/**
 * Infer session config from the phases that were completed.
 * Config is not exported, so it's always reconstructed from phases on import.
 */
internal fun inferConfigFromPhases(phases: List<PhaseData>): SessionConfig {
    fun minutesFor(size: PhaseSize) =
        phases.find { it.size == size.id }?.dilationMinutes ?: PHASE_SKIPPED

    val small = minutesFor(PhaseSize.SMALL)
    val medium = minutesFor(PhaseSize.MEDIUM)
    val large = minutesFor(PhaseSize.LARGE)
    val xl = minutesFor(PhaseSize.XL)
    val custom = phases.filter { !PhaseSize.isStandard(it.size) }
        .associate { it.size to it.dilationMinutes }
        .ifEmpty { null }

    // Check if any phase has depth recorded
    val hasDepth = phases.any { it.depthCm != null }

    val actionTime = phases.firstOrNull()?.actionTime ?: 15
    val pauseSeconds = phases.firstOrNull()?.pauseSeconds ?: 0

    return SessionConfig(small, medium, large, xl, actionTime, recordDepth = hasDepth,
        pauseSeconds = pauseSeconds, custom = custom)
}

/**
 * Local custom sizes plus every custom size from the export whose UUID is not known locally; a
 * local size with the same UUID keeps its own name and color. A phase whose size is neither
 * standard nor defined anywhere (e.g. a hand-edited file) gets a placeholder size, so it can be
 * renamed and is never orphaned. Exports from before custom sizes existed add nothing.
 */
@Suppress("SENSELESS_COMPARISON")
internal fun mergeCustomSizes(local: List<CustomSize>, exportData: ExportData): List<CustomSize> {
    val result = local.toMutableList()
    val knownIds = local.map { it.id }.toHashSet()
    exportData.sizes?.forEach { sizeExport ->
        if (sizeExport.id != null && sizeExport.id !in knownIds && !PhaseSize.isStandard(sizeExport.id)) {
            val color = SizeColor.entries.firstOrNull { it.name == sizeExport.color } ?: SizeColor.BLUE_GREY
            result += CustomSize(
                id = sizeExport.id,
                name = sizeExport.name?.takeIf { it.isNotBlank() } ?: "Imported size",
                color = color
            )
            knownIds += sizeExport.id
        }
    }
    exportData.sessions.flatMap { it.phases }.map { it.size }.distinct().forEach { id ->
        if (id != null && id !in knownIds && !PhaseSize.isStandard(id)) {
            result += CustomSize(id = id, name = "Imported size", color = SizeColor.BLUE_GREY)
            knownIds += id
        }
    }
    return result
}

/**
 * Wrapper class for export data with metadata.
 * [day0Date] is nullable for backward compatibility —
 * older exports that lack this field will deserialize it as null.
 */
@Persisted
data class MilestoneExport(
    val date: String,
    val comment: String = ""
)

@Persisted
data class TagExport(val id: String, val name: String, val color: String)

/** A custom size definition; fields nullable because Gson may leave them null on bad input. */
@Persisted
data class SizeExport(val id: String?, val name: String?, val color: String?)

@Persisted
data class ExportData(
    val exportDate: String,
    val appVersion: String,
    val day0Date: String? = null,
    val milestones: List<MilestoneExport>? = null,
    val tags: List<TagExport>? = null,
    val sizes: List<SizeExport>? = null,
    val sessions: List<SessionExport>
)

/**
 * Session with human-readable timestamp for export
 */
@Persisted
data class SessionExport(
    val id: String,
    val phases: List<PhaseData>,
    val totalSeconds: Long,
    val timestamp: String,
    val tagIds: List<String>? = null,
    val note: String? = null,
    val startTimestamp: String? = null
)

/** "1 session", "3 sessions". */
internal fun countOf(n: Int, noun: String): String = if (n == 1) "1 $noun" else "$n ${noun}s"

/**
 * An export file once unreadable entries are taken out. [dropped] lists what was, one item per
 * kind ("2 sessions"). [milestones] is null when the file has none (keep the local ones).
 */
internal class ReadExport(
    val sessions: List<Session>,
    val tags: List<Tag>,
    val milestones: List<Milestone>?,
    val day0Date: Long?,
    /** Valid size definitions and the kept sessions, for [mergeCustomSizes]. */
    val sizeData: ExportData,
    val dropped: List<String>
)

private fun parseIsoDate(value: String?): Long? =
    value?.let {
        try {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault()).parse(it)?.time
        } catch (e: Exception) {
            null
        }
    }

/**
 * Reads an export file entry by entry, so one bad entry costs only itself instead of failing
 * the whole import. Returns null when the text is not an export at all (not a JSON object, or
 * no sessions list). A session is unreadable without an id, phases with a size, or a valid date.
 */
// Gson ignores Kotlin nullability: "non-null" fields of a bad entry can still be null, so the
// null checks and elvis defaults below are needed even where the compiler calls them useless.
@Suppress("SENSELESS_COMPARISON", "USELESS_ELVIS")
internal fun readExport(json: String): ReadExport? {
    val root = try { JsonParser.parseString(json) } catch (e: JsonParseException) { return null }
    if (!root.isJsonObject) return null
    val obj = root.asJsonObject
    if (obj.get("sessions")?.isJsonArray != true) return null
    val dropped = mutableListOf<String>()

    /** Entries of list [key] that parse as [cls] and pass [valid]; null when the list is absent. */
    fun <T> readList(key: String, noun: String, cls: Class<T>, valid: (T) -> Boolean): List<T>? {
        val element = obj.get(key)
        if (element == null || element.isJsonNull) return null
        if (!element.isJsonArray) { dropped += "the $noun list"; return null }
        var bad = 0
        val items = element.asJsonArray.mapNotNull { el ->
            val item = try { sessionsGson.fromJson(el, cls) } catch (e: RuntimeException) { null }
            if (item != null && valid(item)) item else { bad++; null }
        }
        if (bad > 0) dropped += countOf(bad, noun)
        return items
    }

    val sessionExports = readList("sessions", "session", SessionExport::class.java) { s ->
        !s.id.isNullOrBlank() && s.phases != null && s.phases.all { it != null && it.size != null } &&
            parseIsoDate(s.timestamp) != null
    }.orEmpty()
    val sessions = sessionExports.map { s ->
        Session(
            id = s.id,
            config = inferConfigFromPhases(s.phases), // config is never exported
            phases = s.phases,
            totalSeconds = s.totalSeconds,
            timestamp = parseIsoDate(s.timestamp)!!,
            tagIds = s.tagIds?.filterNotNull() ?: emptyList(),
            note = s.note ?: "",
            // Absent in older exports; withNullDefaults() derives it on load.
            startTimestamp = parseIsoDate(s.startTimestamp)
        )
    }

    val tags = readList("tags", "tag", TagExport::class.java) { t ->
        t.id != null && t.name != null && TagColor.entries.any { it.name == t.color }
    }.orEmpty().map { Tag(id = it.id, name = it.name, color = TagColor.valueOf(it.color)) }

    val milestones = readList("milestones", "milestone", MilestoneExport::class.java) { m ->
        parseIsoDate(m.date) != null
    }?.map { Milestone(parseIsoDate(it.date)!!, it.comment ?: "") }

    val sizes = readList("sizes", "custom size", SizeExport::class.java) { it.id != null }

    val day0Element = obj.get("day0Date")
    val day0Date = if (day0Element == null || day0Element.isJsonNull) null else {
        val text = if (day0Element.isJsonPrimitive) day0Element.asString else null
        parseIsoDate(text).also { if (it == null) dropped += "the Day 0 date" }
    }

    return ReadExport(
        sessions = sessions,
        tags = tags,
        milestones = milestones,
        day0Date = day0Date,
        sizeData = ExportData(exportDate = "", appVersion = "", sizes = sizes, sessions = sessionExports),
        dropped = dropped
    )
}

/** Readable sessions from stored JSON, and whether anything in it had to be dropped. */
internal class ParsedSessions(val sessions: List<Session>, val damaged: Boolean)

private val sessionsGson: Gson = GsonBuilder()
    .registerTypeAdapterFactory(LegacyPhaseDurationAdapterFactory)
    .create()

/**
 * Parses stored sessions record by record, so one bad record costs only itself. Never throws:
 * unparseable JSON yields no sessions, marked damaged.
 */
internal fun parseSessions(json: String): ParsedSessions {
    val root = try {
        JsonParser.parseString(json)
    } catch (e: JsonParseException) {
        return ParsedSessions(emptyList(), damaged = true)
    }
    if (root.isJsonNull) return ParsedSessions(emptyList(), damaged = false)
    if (!root.isJsonArray) return ParsedSessions(emptyList(), damaged = true)
    var damaged = false
    val sessions = root.asJsonArray.mapNotNull { element ->
        val session = try {
            sessionsGson.fromJson(element, Session::class.java)
        } catch (e: RuntimeException) {
            null
        }
        if (session != null && session.hasRequiredFields()) session.withNullDefaults()
        else { damaged = true; null }
    }
    return ParsedSessions(sessions, damaged)
}

/**
 * Gson fills missing fields with null even on non-nullable Kotlin types; a record without
 * these would crash wherever it is used, so it counts as unreadable.
 */
@Suppress("SENSELESS_COMPARISON")
private fun Session.hasRequiredFields(): Boolean =
    id != null && config != null && phases != null && phases.all { it != null && it.size != null }

// Gson sets missing fields to null even on non-nullable Kotlin types.
// This patches sessions deserialized from older JSON that predate tagIds/note.
// startTimestamp is derived from timestamp/totalSeconds for records saved before it existed.
@Suppress("SENSELESS_COMPARISON")
private fun Session.withNullDefaults() = copy(
    tagIds = if (tagIds == null) emptyList() else tagIds,
    note = if (note == null) "" else note,
    startTimestamp = startTimestamp ?: (timestamp - totalSeconds * 1000)
)

/**
 * Convert Session to SessionExport with ISO timestamp
 */
fun Session.toExport(): SessionExport {
    val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.getDefault())
    return SessionExport(
        id = id,
        phases = phases,
        totalSeconds = totalSeconds,
        timestamp = isoFormat.format(Date(timestamp)),
        tagIds = tagIds.ifEmpty { null },
        note = note.ifBlank { null },
        startTimestamp = startTimestamp?.let { isoFormat.format(Date(it)) }
    )
}

/**
 * Result of an import operation
 */
sealed class ImportResult {
    /**
     * [skipped]: sessions already present. [dropped]: what could not be read and was left out,
     * one item per kind, e.g. "2 sessions", "1 tag"; empty when everything was read.
     */
    data class Success(val imported: Int, val skipped: Int, val dropped: List<String> = emptyList()) : ImportResult()
    data class Error(val message: String) : ImportResult()
}

/**
 * Result of an export operation
 */
sealed class ExportResult {
    data class Success(val filename: String) : ExportResult()
    data class Error(val message: String) : ExportResult()
}

fun calculateSimpleAverage(values: List<Double>): Double {
    if (values.isEmpty()) return 0.0
    return values.average()
}


/**
 * Reads [SessionConfig] phase durations written by app versions where they were a
 * `PhaseDuration` enum ("SKIP", "FIVE", "TEN", "FIFTEEN", "THIRTY") and turns them into
 * plain minute counts. Durations are always written as integers.
 */
private object LegacyPhaseDurationAdapterFactory : TypeAdapterFactory {
    private val legacyMinutes = mapOf(
        "SKIP" to PHASE_SKIPPED,
        "FIVE" to 5,
        "TEN" to 10,
        "FIFTEEN" to 15,
        "THIRTY" to 30
    )
    private val durationFields = listOf("small", "medium", "large", "xl")

    override fun <T : Any?> create(gson: Gson, type: TypeToken<T>): TypeAdapter<T>? {
        if (type.rawType != SessionConfig::class.java) return null
        val delegate = gson.getDelegateAdapter(this, type)
        val elementAdapter = gson.getAdapter(JsonElement::class.java)
        return object : TypeAdapter<T>() {
            override fun write(out: JsonWriter, value: T) = delegate.write(out, value)

            override fun read(reader: JsonReader): T {
                val element = elementAdapter.read(reader)
                if (element != null && element.isJsonObject) {
                    val obj = element.asJsonObject
                    durationFields.forEach { field ->
                        val value = obj.get(field)
                        if (value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) {
                            obj.addProperty(field, legacyMinutes[value.asString] ?: PHASE_SKIPPED)
                        }
                    }
                }
                return delegate.fromJsonTree(element)
            }
        }
    }
}
