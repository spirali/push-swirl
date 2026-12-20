package org.kreatrix.pushswirl

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.util.Locale
import java.util.UUID

sealed class AppScreen {
    object Home : AppScreen()
    object NewSession : AppScreen()
    data class ActiveSession(val config: SessionConfig) : AppScreen()
    object SessionHistory : AppScreen()
    data class EditSession(val session: Session) : AppScreen()
    object Statistics : AppScreen()
    object StatsFilter : AppScreen()
    object Settings : AppScreen()
    object ImportExport : AppScreen()
}

sealed class SessionState {
    object Idle : SessionState()
    // phase = size id (see PhaseSize / CustomSize)
    data class TTD(val phase: String) : SessionState()
    data class DepthInput(val phase: String) : SessionState()
    data class Dilation(val phase: String, val action: DilationAction) : SessionState()
    object TagNoteInput : SessionState()
}

sealed class HistorySortField {
    object Date : HistorySortField()
    object SessionLength : HistorySortField()
    /** TTD of the phase with size id [sizeId]; sessions without that phase sort last. */
    data class Ttd(val sizeId: String) : HistorySortField()
}

/**
 * Process-wide home of [SessionViewModel]. The session clock runs in the ViewModel, so it must not
 * be cleared when MainActivity finishes (swiped from recents, closed by the system while in the
 * background): the foreground service keeps the process alive, and the session keeps timing,
 * playing cues and updating its notification. A new MainActivity picks the same instance up.
 */
object SessionScope : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
}

class SessionViewModel(application: Application) : AndroidViewModel(application) {

    private val storage = SessionStorage(application)
    var currentScreen by mutableStateOf<AppScreen>(AppScreen.Home)

    // Session configuration
    var sessionConfig by mutableStateOf(storage.getLastSessionConfig() ?: SessionConfig())

    // Notification settings
    var notificationSettings by mutableStateOf(storage.loadNotificationSettings())

    // App settings
    var keepScreenOn by mutableStateOf(storage.loadKeepScreenOn())
    var wakeLockEnabled by mutableStateOf(storage.loadWakeLockEnabled())
    /** Whether leaving the app during a session shrinks it into a picture-in-picture window. */
    var pipEnabled by mutableStateOf(storage.loadPipEnabled())
        private set
    var themeMode by mutableStateOf(storage.loadThemeMode())
    /** Unit used to show/enter depth; depth itself is always stored in cm. */
    var depthUnit by mutableStateOf(storage.loadDepthUnit())
        private set
    var countdownEnabled by mutableStateOf(storage.loadCountdownEnabled())
    var countdownIntervalMinutes by mutableIntStateOf(storage.loadCountdownIntervalMinutes())
    var reminderEnabled by mutableStateOf(storage.loadReminderEnabled())
        private set
    var reminderMinutesBefore by mutableIntStateOf(storage.loadReminderMinutesBefore())
        private set
    var customPhaseTimes by mutableStateOf(storage.loadCustomPhaseTimes())
        private set
    var day0Date by mutableStateOf(storage.loadDay0Date())
    var milestones by mutableStateOf(storage.loadMilestones())
    var tags by mutableStateOf(storage.loadTags())
        private set
    /** User-defined sizes in phase order (they run after the standard sizes). */
    var customSizes by mutableStateOf(storage.loadCustomSizes())
        private set
    /** Ids of standard sizes hidden in Settings → Sizes; they are not offered in New Session. */
    var hiddenStandardSizes by mutableStateOf(storage.loadHiddenStandardSizes())
        private set

    // Interrupted session resume
    var pendingResume by mutableStateOf<ActiveSessionSnapshot?>(null)
        private set

    // Active session state
    var sessionState by mutableStateOf<SessionState>(SessionState.Idle)
    var activePhases by mutableStateOf<List<String>>(emptyList())
    var currentPhaseIndex by mutableIntStateOf(0)
    var dilationPaused by mutableStateOf(false)

    // Depth recording
    var currentDepthInput by mutableStateOf(14f)
        private set

    // ============================================================================
    // ABSOLUTE TIME TRACKING - survives device sleep
    // Using SystemClock.elapsedRealtime() which continues during sleep
    // ============================================================================

    // TTD (Time To Depth) - counts UP from 0
    var ttdRunning by mutableStateOf(false)
    private var ttdStartTime = 0L           // elapsedRealtime when TTD started
    private var ttdAccumulatedMs = 0L       // accumulated time if paused

    // Exposed TTD seconds as mutable state (updated by timer loop)
    var ttdSeconds by mutableLongStateOf(0L)
        private set

    // Dilation timer - counts DOWN
    var dilationTotalSeconds by mutableIntStateOf(0)
    private var dilationStartTime = 0L      // elapsedRealtime when dilation started
    private var dilationAccumulatedMs = 0L  // accumulated elapsed time before pause

    // Exposed remaining seconds as mutable state (updated by timer loop)
    var dilationRemainingSeconds by mutableIntStateOf(0)
        private set

    var actionRemainingSeconds by mutableIntStateOf(sessionConfig.actionTime)
        private set

    // Inter-action rest ("Pause"): active flag + remaining seconds, for the active-session UI.
    var inActionPause by mutableStateOf(false)
        private set
    var actionPauseRemainingSeconds by mutableIntStateOf(0)
        private set
    private var actionPauseEndTime = 0L
    private var pendingActionIndex = -1

    // Session tracking
    private val completedPhases = mutableStateListOf<PhaseData>()
    private var sessionStartTime = 0L
    // Captured when dilation ends; keeps totalSeconds from growing while depth input is open
    private var sessionEndTime = 0L
    private var sessionId = ""

    // Store TTD value when finishing (before state changes)
    private var lastTtdSeconds = 0L

    // Store early finish seconds remaining (null if not early finished)
    private var earlyFinishSecondsRemaining: Int? = null

    // Store depth for current phase
    private var currentPhaseDepth: Float? = null

    // Pending tags/note collected on the TagNoteInput screen before finishSession()
    private var pendingTagIds: List<String> = emptyList()
    private var pendingNote: String = ""

    // Timer jobs
    private var ttdJob: Job? = null
    private var dilationJob: Job? = null

    // Track last action index to detect changes for notifications
    private var lastNotifiedActionIndex = -1

    // Service
    private var timerService: TimerService? = null
    private var serviceBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as TimerService.TimerBinder
            timerService = binder.getService()
            serviceBound = true
            // Push full settings (incl. custom sound URIs, which the start intent doesn't carry).
            timerService?.updateNotificationSettings(notificationSettings)
            // The notification's buttons act on this session, so both stay in step.
            timerService?.onPauseToggle = { toggleTimerFromNotification() }
            timerService?.onDepthReached = { finishTtdFromNotification() }
            timerService?.onEarlyExit = { earlyFinishFromNotification() }
            pushTimerStateToService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
            timerService = null
        }
    }

    /**
     * Unbinds and drops the notification callbacks. unbindService() does NOT call
     * onServiceDisconnected, so without this the service would keep invoking a dead
     * ViewModel and its notification buttons would silently do nothing.
     */
    private fun detachFromService() {
        timerService?.let {
            it.onPauseToggle = null
            it.onDepthReached = null
            it.onEarlyExit = null
        }
        if (serviceBound) {
            getApplication<Application>().unbindService(serviceConnection)
            serviceBound = false
        }
        timerService = null
    }

    // History and stats
    var sessions by mutableStateOf(storage.loadSessions())
    var historySortField by mutableStateOf<HistorySortField>(HistorySortField.Date)
    var historySortAscending by mutableStateOf(false)

    /** Every way History can be sorted: date, length, then the TTD of each size. */
    val historySortOptions: List<HistorySortField>
        get() = listOf(HistorySortField.Date, HistorySortField.SessionLength) +
            allSizes.map { HistorySortField.Ttd(it.id) }

    fun historySortLabel(field: HistorySortField): String = when (field) {
        HistorySortField.Date -> "Date"
        HistorySortField.SessionLength -> "Length"
        is HistorySortField.Ttd -> "TTD ${sizeLabel(field.sizeId)}"
    }

    val sortedSessions: List<Session>
        get() {
            fun Session.ttdFor(size: String): Long =
                phases.find { it.size == size }?.ttdSeconds ?: Long.MAX_VALUE
            val cmp = Comparator<Session> { a, b ->
                when (val field = historySortField) {
                    HistorySortField.Date          -> a.timestamp.compareTo(b.timestamp)
                    HistorySortField.SessionLength -> a.totalSeconds.compareTo(b.totalSeconds)
                    is HistorySortField.Ttd        -> a.ttdFor(field.sizeId).compareTo(b.ttdFor(field.sizeId))
                }
            }
            return if (historySortAscending) sessions.sortedWith(cmp) else sessions.sortedWith(cmp.reversed())
        }

    fun updateSession(session: Session) {
        storage.saveOrUpdateSession(session)
        sessions = storage.loadSessions()
        stats = recomputeStats()
        refreshWidgetAndReminder()
    }

    private val savedFilter = storage.loadStatsFilter()
    var statsFilterDays: Int? by mutableStateOf(savedFilter.days)
    var statsExcludedPeriodKeys: Set<Long?> by mutableStateOf(savedFilter.excludedPeriodKeys)
    var statsFilterTagIds: Set<String> by mutableStateOf(savedFilter.tagIds)
    var stats by mutableStateOf(recomputeStats())

    fun updateStatsFilter(days: Int?, excludedPeriodKeys: Set<Long?>, tagIds: Set<String>) {
        statsFilterDays = days
        statsExcludedPeriodKeys = excludedPeriodKeys
        statsFilterTagIds = tagIds
        storage.saveStatsFilter(days, excludedPeriodKeys, tagIds)
        stats = recomputeStats()
    }

    private fun recomputeStats(): SessionStats =
        storage.calculateStatsFromSessions(filteredStatsSessions())

    private fun filteredStatsSessions(): List<Session> {
        val cutoff = statsFilterDays?.let { System.currentTimeMillis() - it * 24L * 60 * 60 * 1000 }
        var result = if (cutoff != null) sessions.filter { it.timestamp >= cutoff } else sessions
        if (statsExcludedPeriodKeys.isNotEmpty()) {
            val sortedMilestones = milestones.sortedBy { it.date }
            result = result.filter { session ->
                var key: Long? = null
                for (m in sortedMilestones) { if (session.timestamp >= m.date) key = m.date else break }
                key !in statsExcludedPeriodKeys
            }
        }
        if (statsFilterTagIds.isNotEmpty()) {
            result = result.filter { session -> session.tagIds.any { it in statsFilterTagIds } }
        }
        return result
    }

    // Sizes switched off in the statistics charts. Kept as "hidden" rather than "visible" so a
    // newly added custom size shows up without being switched on first.
    var ttdHiddenSizes by mutableStateOf(emptySet<String>())
        private set

    fun toggleTtdSize(size: String) {
        ttdHiddenSizes = if (size in ttdHiddenSizes) ttdHiddenSizes - size else ttdHiddenSizes + size
    }

    var depthHiddenSizes by mutableStateOf(emptySet<String>())
        private set

    fun toggleDepthSize(size: String) {
        depthHiddenSizes = if (size in depthHiddenSizes) depthHiddenSizes - size else depthHiddenSizes + size
    }

    init {
        pendingResume = storage.loadActiveSessionSnapshot()
        AutoExport.init(application)
        AutoExport.runIfDue(application)
    }

    // ============================================================================
    // HELPER FUNCTIONS - calculate time from absolute clock
    // ============================================================================

    private fun calculateTtdSeconds(): Long {
        if (!ttdRunning) return ttdAccumulatedMs / 1000
        val elapsed = ttdAccumulatedMs + (SystemClock.elapsedRealtime() - ttdStartTime)
        return elapsed / 1000
    }

    private fun calculateDilationElapsedMs(): Long {
        return if (dilationPaused) {
            dilationAccumulatedMs
        } else {
            dilationAccumulatedMs + (SystemClock.elapsedRealtime() - dilationStartTime)
        }
    }

    private fun calculateDilationRemainingSeconds(): Int {
        if (dilationTotalSeconds == 0) return 0
        val elapsedMs = calculateDilationElapsedMs()
        val remainingMs = (dilationTotalSeconds * 1000L) - elapsedMs
        return (remainingMs.coerceAtLeast(0) / 1000).toInt()
    }

    private fun calculateActionRemainingSeconds(): Int {
        if (sessionConfig.actionTime == 0) return calculateDilationRemainingSeconds()
        if (dilationTotalSeconds == 0) return sessionConfig.actionTime
        val elapsedMs = calculateDilationElapsedMs()
        val elapsedSeconds = (elapsedMs / 1000).toInt()
        val intoCurrentAction = elapsedSeconds % sessionConfig.actionTime
        return sessionConfig.actionTime - intoCurrentAction
    }

    private fun calculateCurrentActionIndex(): Int {
        if (sessionConfig.actionTime == 0) return 0
        if (dilationTotalSeconds == 0) return 0
        val elapsedMs = calculateDilationElapsedMs()
        val elapsedSeconds = (elapsedMs / 1000).toInt()
        return elapsedSeconds / sessionConfig.actionTime
    }

    // ============================================================================
    // UPDATE FUNCTION - refreshes all time-based state values
    // ============================================================================

    private fun updateTimeDisplays() {
        ttdSeconds = calculateTtdSeconds()
        dilationRemainingSeconds = calculateDilationRemainingSeconds()
        actionRemainingSeconds = calculateActionRemainingSeconds()
    }

    // ============================================================================
    // NAVIGATION & CONFIG
    // ============================================================================

    /** True while a session is actually on the clock, i.e. worth showing in a PiP window. */
    val isSessionActive: Boolean
        get() = sessionState !is SessionState.Idle

    fun navigateTo(screen: AppScreen) {
        currentScreen = screen
    }

    /** Settings section (by title) to show when Settings next composes; consumed by SettingsScreen. */
    var pendingSettingsSection by mutableStateOf<String?>(null)

    /** Opens Settings at section [title], unless a session is running (that screen stays put). */
    fun openSettingsSection(title: String) {
        if (isSessionActive) return
        pendingSettingsSection = title
        currentScreen = AppScreen.Settings
    }

    fun updateConfig(config: SessionConfig) {
        sessionConfig = config
    }

    fun updateNotificationSettings(settings: NotificationSettings) {
        notificationSettings = settings
        storage.saveNotificationSettings(settings)
        timerService?.updateNotificationSettings(settings)
    }

    fun updateKeepScreenOn(enabled: Boolean) {
        keepScreenOn = enabled
        storage.saveKeepScreenOn(enabled)
    }

    fun updateWakeLockEnabled(enabled: Boolean) {
        wakeLockEnabled = enabled
        storage.saveWakeLockEnabled(enabled)
    }

    fun updatePipEnabled(enabled: Boolean) {
        pipEnabled = enabled
        storage.savePipEnabled(enabled)
    }

    fun updateThemeMode(mode: ThemeMode) {
        themeMode = mode
        storage.saveThemeMode(mode)
    }

    fun updateDepthUnit(unit: DepthUnit) {
        depthUnit = unit
        storage.saveDepthUnit(unit)
    }

    fun updateCountdownEnabled(enabled: Boolean) {
        countdownEnabled = enabled
        storage.saveCountdownEnabled(enabled)
        refreshWidgetAndReminder()
    }

    fun updateCountdownIntervalMinutes(minutes: Int) {
        countdownIntervalMinutes = minutes
        storage.saveCountdownIntervalMinutes(minutes)
        refreshWidgetAndReminder()
    }

    fun updateReminderEnabled(enabled: Boolean) {
        reminderEnabled = enabled
        storage.saveReminderEnabled(enabled)
        SessionReminder.reschedule(getApplication())
    }

    /** Minutes before a planned session that the reminder fires; clamped to 1..600. */
    fun updateReminderMinutesBefore(minutes: Int) {
        val clamped = minutes.coerceIn(MIN_REMINDER_MINUTES, MAX_REMINDER_MINUTES)
        reminderMinutesBefore = clamped
        storage.saveReminderMinutesBefore(clamped)
        SessionReminder.reschedule(getApplication())
    }

    /**
     * The widget and the reminder both read from storage and both depend on the last session,
     * so refresh them together after anything that moves either.
     */
    private fun refreshWidgetAndReminder() {
        SessionWidget.refresh(getApplication())
        SessionReminder.reschedule(getApplication())
        AutoExport.runIfDue(getApplication())
    }

    /** After a change to exported data that does not move the widget or reminder (tags, milestones, sizes). */
    private fun exportIfDue() {
        AutoExport.runIfDue(getApplication())
    }

    /** Sets the custom (rightmost) duration offered for size [sizeId]; clamped to 1..99 minutes. */
    fun updateCustomPhaseTime(sizeId: String, minutes: Int) {
        customPhaseTimes = customPhaseTimes.withSize(sizeId, minutes)
        storage.saveCustomPhaseTimes(customPhaseTimes)
    }

    // ============================================================================
    // SIZES - the four standard ones plus user-defined custom sizes
    // ============================================================================

    /** All sizes in phase order: standard first, then custom in the user's order. */
    val allSizes: List<SizeInfo>
        get() = PhaseSize.entries.map { SizeInfo(it.id, it.label, it.colorArgb, isCustom = false) } +
            customSizes.map { SizeInfo(it.id, it.name, it.color.argb, isCustom = true) }

    /** Display data for a size id; an id with no definition (should not happen) shows as "Unknown". */
    fun sizeInfo(sizeId: String): SizeInfo =
        PhaseSize.fromId(sizeId)?.let { SizeInfo(it.id, it.label, it.colorArgb, isCustom = false) }
            ?: customSizes.firstOrNull { it.id == sizeId }?.let { SizeInfo(it.id, it.name, it.color.argb, isCustom = true) }
            ?: SizeInfo(sizeId, "Unknown", SizeColor.BLUE_GREY.argb, isCustom = true)

    fun sizeLabel(sizeId: String): String = sizeInfo(sizeId).label

    /** Upper-case heading used on the session, history and edit screens ("MEDIUM"). */
    fun sizeTitle(sizeId: String): String = sizeLabel(sizeId).uppercase(Locale.getDefault())

    /** True when [name] would clash with another size (case-insensitive); [exceptId] is the size being edited. */
    fun isSizeNameTaken(name: String, exceptId: String? = null): Boolean =
        allSizes.any { it.id != exceptId && it.label.equals(name.trim(), ignoreCase = true) }

    /** Number of recorded sessions with a phase of size [sizeId] (incl. an interrupted session). */
    fun sessionCountUsingSize(sizeId: String): Int {
        val recorded = sessions.count { s -> s.phases.any { it.size == sizeId } }
        val interrupted = pendingResume?.let { snap ->
            val inSnapshot = snap.completedPhases.any { it.size == sizeId } ||
                snap.sessionConfig.getDuration(sizeId) != PHASE_SKIPPED
            if (inSnapshot && sessions.none { it.id == snap.sessionId }) 1 else 0
        } ?: 0
        return recorded + interrupted
    }

    fun setStandardSizeHidden(size: PhaseSize, hidden: Boolean) {
        hiddenStandardSizes = if (hidden) hiddenStandardSizes + size.id else hiddenStandardSizes - size.id
        storage.saveHiddenStandardSizes(hiddenStandardSizes)
    }

    fun addCustomSize(size: CustomSize) {
        customSizes = customSizes + size
        storage.saveCustomSizes(customSizes)
        exportIfDue()
    }

    fun updateCustomSize(updated: CustomSize) {
        customSizes = customSizes.map { if (it.id == updated.id) updated else it }
        storage.saveCustomSizes(customSizes)
        exportIfDue()
    }

    /** Moves a custom size one step earlier ([delta] = -1) or later (+1) in the phase order. */
    fun moveCustomSize(sizeId: String, delta: Int) {
        val from = customSizes.indexOfFirst { it.id == sizeId }
        val to = from + delta
        if (from < 0 || to !in customSizes.indices) return
        customSizes = customSizes.toMutableList().apply { add(to, removeAt(from)) }
        storage.saveCustomSizes(customSizes)
        exportIfDue()
    }

    /**
     * Deletes a custom size. Refused (returns false) while any session, including an interrupted
     * one, still has a phase of that size, so recorded data never loses its size.
     */
    fun removeCustomSize(sizeId: String): Boolean {
        if (isSizeInActiveSession(sizeId) || sessionCountUsingSize(sizeId) > 0) return false
        customSizes = customSizes.filter { it.id != sizeId }
        storage.saveCustomSizes(customSizes)
        exportIfDue()
        if (sizeId in customPhaseTimes.custom) {
            customPhaseTimes = customPhaseTimes.copy(custom = customPhaseTimes.custom - sizeId)
            storage.saveCustomPhaseTimes(customPhaseTimes)
        }
        sessionConfig.custom?.let { if (sizeId in it) sessionConfig = sessionConfig.copy(custom = it - sizeId) }
        ttdHiddenSizes = ttdHiddenSizes - sizeId
        depthHiddenSizes = depthHiddenSizes - sizeId
        if ((historySortField as? HistorySortField.Ttd)?.sizeId == sizeId) historySortField = HistorySortField.Date
        return true
    }

    /** A running session counts as a use, even before its first phase is recorded. */
    private fun isSizeInActiveSession(sizeId: String): Boolean =
        sessionState !is SessionState.Idle && sizeId in activePhases

    fun updateDay0Date(epochMillis: Long?) {
        day0Date = epochMillis
        storage.saveDay0Date(epochMillis)
        refreshWidgetAndReminder()
    }

    fun addMilestone(milestone: Milestone) {
        val updated = (milestones + milestone).sortedBy { it.date }
        milestones = updated
        storage.saveMilestones(updated)
        exportIfDue()
    }

    fun removeMilestone(milestone: Milestone) {
        val updated = milestones - milestone
        milestones = updated
        storage.saveMilestones(updated)
        exportIfDue()
    }

    fun updateMilestoneComment(milestone: Milestone, newComment: String) {
        val updated = milestones.map { if (it == milestone) it.copy(comment = newComment) else it }
        milestones = updated
        storage.saveMilestones(updated)
        exportIfDue()
    }

    fun addTag(tag: Tag) {
        tags = tags + tag
        storage.saveTags(tags)
        exportIfDue()
    }

    fun removeTag(tag: Tag) {
        tags = tags.filter { it.id != tag.id }
        storage.saveTags(tags)
        val updatedSessions = sessions.map { session ->
            if (tag.id in session.tagIds) session.copy(tagIds = session.tagIds - tag.id)
            else session
        }
        if (updatedSessions != sessions) {
            updatedSessions.forEach { storage.saveOrUpdateSession(it) }
            sessions = storage.loadSessions()
            stats = recomputeStats()
        }
        exportIfDue()
    }

    fun updateTag(updated: Tag) {
        tags = tags.map { if (it.id == updated.id) updated else it }
        storage.saveTags(tags)
        exportIfDue()
    }

    // ============================================================================
    // DEPTH INPUT
    // ============================================================================

    fun updateDepthInput(depth: Float) {
        currentDepthInput = depth.coerceIn(0.1f, 99.9f)
    }

    fun confirmDepth() {
        currentPhaseDepth = currentDepthInput
        saveCurrentPhaseAndAdvance()
    }

    // ============================================================================
    // SESSION LIFECYCLE
    // ============================================================================

    fun startSession() {
        activePhases = sessionConfig.getActivePhases(customSizes.map { it.id })
        if (activePhases.isEmpty()) return

        currentPhaseIndex = 0
        completedPhases.clear()
        sessionStartTime = System.currentTimeMillis()
        sessionId = UUID.randomUUID().toString()

        startTimerService()

        startTTDForCurrentPhase()
        currentScreen = AppScreen.ActiveSession(sessionConfig)
        saveSessionSnapshot()
        refreshWidgetAndReminder()
    }

    /**
     * Starts the foreground service and binds to it. startForegroundService (not startService)
     * so the start is allowed even when it does not come from a visible screen; the service
     * promotes itself with startForeground() straight away in onStartCommand.
     */
    private fun startTimerService() {
        val app = getApplication<Application>()
        val intent = Intent(app, TimerService::class.java).apply {
            putExtra("soundMode", notificationSettings.soundMode.name)
            putExtra("vibrationMode", notificationSettings.vibrationMode.name)
            putExtra("volumeLevel", notificationSettings.volumeLevel)
            putExtra("vibrationAmplitude", notificationSettings.vibrationAmplitude)
            putExtra("wakeLockEnabled", wakeLockEnabled)
        }
        ContextCompat.startForegroundService(app, intent)
        app.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun startTTDForCurrentPhase() {
        val phase = activePhases[currentPhaseIndex]
        sessionState = SessionState.TTD(phase)
        ttdStartTime = 0L
        ttdAccumulatedMs = 0L
        ttdRunning = false
        ttdSeconds = 0L
        earlyFinishSecondsRemaining = null  // Reset early finish tracking
        currentPhaseDepth = null  // Reset depth tracking
        sessionEndTime = 0L  // Resume live clock for next phase

        // Load the last depth for this phase size
        if (sessionConfig.recordDepth) {
            currentDepthInput = storage.getLastDepthForSize(phase)
        }
        pushTimerStateToService()
    }

    // ============================================================================
    // ONGOING NOTIFICATION - mirrors the active-session screen
    // ============================================================================

    /** Formatted TTD elapsed time for the notification; null while the TTD timer is blinded. */
    private fun ttdNotificationLabel(): String? =
        if (sessionConfig.blindedTtdTimer) null
        else String.format(Locale.getDefault(), "%d:%02d", ttdSeconds / 60, ttdSeconds % 60)

    /** Pushes whatever the session is doing right now to the ongoing notification. */
    private fun pushTimerStateToService() {
        val service = timerService ?: return
        when (val state = sessionState) {
            is SessionState.TTD -> service.updateTtdState(
                phaseLabel = sizeLabel(state.phase),
                elapsedLabel = ttdNotificationLabel(),
                running = ttdRunning,
                canFinish = ttdRunning || ttdSeconds > 0
            )
            is SessionState.Dilation -> service.updateTimerState(
                sizeLabel(state.phase), state.action, dilationRemainingSeconds, actionRemainingSeconds, dilationPaused
            )
            else -> service.clearPhaseActions()
        }
    }

    /**
     * "Pause"/"Resume" in the notification: acts on whichever timer is currently running.
     * Returns false when there is no timer to act on, so the service can fall back to
     * simply reflecting the button press rather than appearing dead.
     */
    private fun toggleTimerFromNotification(): Boolean = when (sessionState) {
        is SessionState.TTD -> {
            if (ttdRunning) pauseTTD() else startTTD()
            true
        }
        is SessionState.Dilation -> {
            toggleDilationPause()
            true
        }
        else -> false
    }

    /** "Depth reached" in the notification: the TTD screen's button. */
    private fun finishTtdFromNotification() {
        if (sessionState is SessionState.TTD && (ttdRunning || ttdSeconds > 0)) finishTTD()
    }

    /** "Early exit" in the notification: the dilation screen's Early Finish. */
    private fun earlyFinishFromNotification() {
        if (sessionState is SessionState.Dilation) earlyFinishDilation()
    }

    fun startTTD() {
        ttdRunning = true
        ttdStartTime = SystemClock.elapsedRealtime()

        // Start a UI refresh loop
        ttdJob = viewModelScope.launch {
            var notifiedSeconds = -1L
            while (isActive && ttdRunning) {
                updateTimeDisplays()
                // The notification only shows whole seconds, so refresh it no faster than that.
                if (ttdSeconds != notifiedSeconds) {
                    notifiedSeconds = ttdSeconds
                    pushTimerStateToService()
                }
                delay(200) // Update UI 5 times per second
            }
        }
    }

    fun pauseTTD() {
        if (ttdRunning) {
            // Save accumulated time before pausing
            ttdAccumulatedMs += SystemClock.elapsedRealtime() - ttdStartTime
        }
        ttdRunning = false
        ttdJob?.cancel()
        updateTimeDisplays() // Final update
        pushTimerStateToService()
    }

    fun finishTTD() {
        // Store the TTD value before stopping
        lastTtdSeconds = calculateTtdSeconds()
        pauseTTD()
        val phase = activePhases[currentPhaseIndex]
        val plannedMinutes = sessionConfig.getDuration(phase)
        saveSessionCheckpoint(PhaseData(
            size = phase,
            ttdSeconds = lastTtdSeconds,
            dilationMinutes = plannedMinutes,
            actionTime = sessionConfig.actionTime,
            pauseSeconds = sessionConfig.pauseSeconds.takeIf { it > 0 },
            earlyFinishSecondsRemaining = plannedMinutes * 60
        ))
        startDilationForCurrentPhase()
    }

    // ============================================================================
    // DILATION PHASE
    // ============================================================================

    private fun startDilationForCurrentPhase() {
        val phase = activePhases[currentPhaseIndex]
        val duration = sessionConfig.getDuration(phase)

        dilationTotalSeconds = duration * 60
        dilationStartTime = SystemClock.elapsedRealtime()
        dilationAccumulatedMs = 0L
        dilationPaused = false
        inActionPause = false
        lastNotifiedActionIndex = -1
        earlyFinishSecondsRemaining = null  // Reset early finish tracking

        sessionState = SessionState.Dilation(phase, DilationAction.PUSH)
        updateTimeDisplays()
        pushTimerStateToService()

        startDilationTimer()
        saveSessionSnapshot()
    }

    private fun startDilationTimer(isResume: Boolean = false) {
        dilationJob = viewModelScope.launch {
            if (!isResume) {
                timerService?.makeNotification(NotificationEvent.PUSH_BEGIN)
                lastNotifiedActionIndex = 0
            }

            while (isActive && calculateDilationRemainingSeconds() > 0) {
                if (dilationPaused) {
                    delay(200)
                    continue
                }

                if (inActionPause) {
                    // Resting between actions: the dilation clock stays frozen.
                    val now = SystemClock.elapsedRealtime()
                    actionPauseRemainingSeconds =
                        (((actionPauseEndTime - now) + 999) / 1000).toInt().coerceAtLeast(0)
                    timerService?.updateTimerState(
                        (sessionState as? SessionState.Dilation)?.phase?.let(::sizeLabel), null,
                        dilationRemainingSeconds, actionPauseRemainingSeconds, dilationPaused
                    )
                    if (now >= actionPauseEndTime) {
                        // Rest over: resume the clock and begin the deferred action.
                        dilationStartTime = now
                        inActionPause = false
                        actionPauseRemainingSeconds = 0
                        lastNotifiedActionIndex = pendingActionIndex
                        val currentAction = if (pendingActionIndex % 2 == 0) DilationAction.PUSH else DilationAction.SWIRL
                        sessionState = SessionState.Dilation(activePhases[currentPhaseIndex], currentAction)
                        if (currentAction == DilationAction.PUSH) {
                            timerService?.makeNotification(NotificationEvent.PUSH_BEGIN)
                        } else {
                            timerService?.makeNotification(NotificationEvent.SWIRL_BEGIN)
                        }
                    }
                    delay(200)
                    continue
                }

                // Update displayed values from absolute time
                updateTimeDisplays()

                // Check if we need to send a notification for a new action
                val currentIdx = calculateCurrentActionIndex()
                if (currentIdx != lastNotifiedActionIndex) {
                    if (sessionConfig.pauseSeconds > 0 && currentIdx > 0) {
                        // Insert a rest before the switched-to action; freeze the dilation clock.
                        val now = SystemClock.elapsedRealtime()
                        dilationAccumulatedMs += now - dilationStartTime
                        dilationStartTime = now
                        inActionPause = true
                        pendingActionIndex = currentIdx
                        actionPauseEndTime = now + sessionConfig.pauseSeconds * 1000L
                        actionPauseRemainingSeconds = sessionConfig.pauseSeconds
                        timerService?.makeNotification(NotificationEvent.PAUSE_BEGIN)
                        saveSessionSnapshot()
                        delay(200)
                        continue
                    }

                    lastNotifiedActionIndex = currentIdx

                    // Update session state with current action
                    val currentAction = if (currentIdx % 2 == 0) DilationAction.PUSH else DilationAction.SWIRL
                    sessionState = SessionState.Dilation(activePhases[currentPhaseIndex], currentAction)

                    // Send notification
                    if (currentAction == DilationAction.PUSH) {
                        timerService?.makeNotification(NotificationEvent.PUSH_BEGIN)
                    } else {
                        timerService?.makeNotification(NotificationEvent.SWIRL_BEGIN)
                    }
                }

                // Update service notification
                val phase = (sessionState as? SessionState.Dilation)?.phase?.let(::sizeLabel)
                val action = (sessionState as? SessionState.Dilation)?.action
                timerService?.updateTimerState(phase, action, dilationRemainingSeconds, actionRemainingSeconds, dilationPaused)

                delay(200) // Check frequently for responsive UI
            }

            if (calculateDilationRemainingSeconds() <= 0) {
                finishDilation()
            }
        }
    }

    fun toggleDilationPause() {
        if (dilationPaused) {
            // Resuming - restart the clock from now
            dilationStartTime = SystemClock.elapsedRealtime()
            dilationPaused = false

            timerService?.setPaused(false)
        } else {
            // Pausing - save accumulated time
            dilationAccumulatedMs += SystemClock.elapsedRealtime() - dilationStartTime
            dilationPaused = true

            timerService?.setPaused(true)
        }
        updateTimeDisplays() // Update UI immediately
        saveSessionSnapshot()
    }

    private fun saveSessionCheckpoint(currentPartialPhase: PhaseData? = null) {
        val phases = completedPhases.toList() + listOfNotNull(currentPartialPhase)
        if (phases.isEmpty()) return
        val effectiveEnd = if (sessionEndTime > 0) sessionEndTime else System.currentTimeMillis()
        storage.saveOrUpdateSession(Session(
            id = sessionId,
            config = sessionConfig,
            phases = phases,
            totalSeconds = (effectiveEnd - sessionStartTime) / 1000,
            timestamp = effectiveEnd,
            startTimestamp = sessionStartTime
        ))
    }

    /**
     * Planned length of the dilation phase in minutes, including any time added mid-phase.
     * Falls back to the configured duration before the phase clock has been set up.
     */
    private fun currentDilationMinutes(): Int =
        if (dilationTotalSeconds > 0) dilationTotalSeconds / 60
        else sessionConfig.getDuration(activePhases[currentPhaseIndex])

    /**
     * Extends the running dilation phase by [minutes]. The added time counts towards the
     * phase's planned length, so the recorded session reflects the longer phase.
     */
    fun addDilationTime(minutes: Int) {
        if (sessionState !is SessionState.Dilation || minutes <= 0) return
        dilationTotalSeconds += minutes * 60
        updateTimeDisplays()
        saveSessionSnapshot()
    }

    // ============================================================================
    // EARLY FINISH - ends dilation phase before timer completes
    // ============================================================================

    fun earlyFinishDilation() {
        // Record the remaining seconds at time of early finish
        earlyFinishSecondsRemaining = calculateDilationRemainingSeconds()

        // Cancel the timer job
        dilationJob?.cancel()

        // Finish the dilation (this will save the phase with early finish info)
        finishDilation()
    }

    private fun finishDilation() {
        dilationJob?.cancel()

        // Make phase end notification
        timerService?.makeNotification(
            if (currentPhaseIndex == activePhases.lastIndex) NotificationEvent.SESSION_END
            else NotificationEvent.PHASE_END
        )

        // Freeze the clock here so depth input time is never counted in session length
        sessionEndTime = System.currentTimeMillis()

        // If depth recording is enabled, show depth input before advancing
        if (sessionConfig.recordDepth) {
            val phase = activePhases[currentPhaseIndex]
            saveSessionCheckpoint(PhaseData(
                size = phase,
                ttdSeconds = lastTtdSeconds,
                dilationMinutes = currentDilationMinutes(),
                actionTime = sessionConfig.actionTime,
                pauseSeconds = sessionConfig.pauseSeconds.takeIf { it > 0 },
                earlyFinishSecondsRemaining = earlyFinishSecondsRemaining
            ))
            sessionState = SessionState.DepthInput(phase)
            pushTimerStateToService()
        } else {
            saveCurrentPhaseAndAdvance()
        }
    }

    private fun saveCurrentPhaseAndAdvance() {
        // Save completed phase (with early finish info and depth if applicable)
        val phase = activePhases[currentPhaseIndex]
        completedPhases.add(
            PhaseData(
                size = phase,
                ttdSeconds = lastTtdSeconds,
                dilationMinutes = currentDilationMinutes(),
                actionTime = sessionConfig.actionTime,
                pauseSeconds = sessionConfig.pauseSeconds.takeIf { it > 0 },
                earlyFinishSecondsRemaining = earlyFinishSecondsRemaining,
                depthCm = currentPhaseDepth
            )
        )
        saveSessionCheckpoint()

        // Reset early finish and depth tracking
        earlyFinishSecondsRemaining = null
        currentPhaseDepth = null

        // Move to next phase or finish session
        currentPhaseIndex++
        if (currentPhaseIndex < activePhases.size) {
            startTTDForCurrentPhase()
            saveSessionSnapshot()
        } else if (sessionConfig.addTagsNoteAtEnd) {
            sessionState = SessionState.TagNoteInput
            pushTimerStateToService()
            saveSessionSnapshot()
        } else {
            finishSession()
        }
    }

    fun confirmTagNote(tagIds: List<String>, note: String) {
        pendingTagIds = tagIds
        pendingNote   = note
        finishSession()
    }

    private fun finishSession() {
        val effectiveEnd = if (sessionEndTime > 0) sessionEndTime else System.currentTimeMillis()
        val totalTime = (effectiveEnd - sessionStartTime) / 1000
        val session = Session(
            id = sessionId,
            config = sessionConfig,
            phases = completedPhases.toList(),
            totalSeconds = totalTime,
            timestamp = effectiveEnd,
            tagIds = pendingTagIds,
            note = pendingNote,
            startTimestamp = sessionStartTime
        )
        storage.saveOrUpdateSession(session)
        storage.clearActiveSessionSnapshot()

        // Stop service
        detachFromService()
        getApplication<Application>().stopService(Intent(getApplication(), TimerService::class.java))

        // Reload data
        sessions = storage.loadSessions()
        stats = recomputeStats()

        currentScreen = AppScreen.Home
        sessionState = SessionState.Idle
        refreshWidgetAndReminder()
    }

    // ============================================================================
    // SESSION MANAGEMENT
    // ============================================================================

    fun deleteSession(sessionId: String) {
        storage.deleteSession(sessionId)
        sessions = storage.loadSessions()
        stats = recomputeStats()
        refreshWidgetAndReminder()
    }

    fun deleteAllSessions() {
        storage.deleteAllSessions()
        sessions = storage.loadSessions()
        stats = recomputeStats()
        refreshWidgetAndReminder()
    }

    // ============================================================================
    // EXPORT & IMPORT
    // ============================================================================

    /**
     * Export all sessions and return Uri for sharing, or null if no sessions.
     */
    fun exportSessions(): android.net.Uri? {
        return storage.exportSessionsToFile()
    }

    /**
     * Save export to Downloads folder.
     */
    fun saveExportToDownloads(): ExportResult {
        return storage.saveExportToDownloads()
    }

    /**
     * Import sessions from a file Uri.
     */
    fun importSessions(uri: android.net.Uri): ImportResult {
        val result = storage.importSessionsFromUri(uri)
        sessions = storage.loadSessions()
        tags = storage.loadTags()
        customSizes = storage.loadCustomSizes()
        stats = recomputeStats()
        refreshWidgetAndReminder()
        return result
    }

    fun importFromButterfly(uri: android.net.Uri): ImportResult {
        val result = storage.importFromButterflyUri(uri)
        sessions = storage.loadSessions()
        stats = recomputeStats()
        refreshWidgetAndReminder()
        return result
    }

    fun cancelSession() {
        ttdJob?.cancel()
        dilationJob?.cancel()
        storage.clearActiveSessionSnapshot()
        stopService()
        resetSessionState()
        currentScreen = AppScreen.Home
        refreshWidgetAndReminder()
    }

    fun saveAndCancelSession() {
        ttdJob?.cancel()
        dilationJob?.cancel()

        // Build the in-progress phase data based on the current state
        val partialPhase: PhaseData? = when (sessionState) {
            is SessionState.Dilation -> {
                val phase = activePhases[currentPhaseIndex]
                PhaseData(
                    size = phase,
                    ttdSeconds = lastTtdSeconds,
                    dilationMinutes = currentDilationMinutes(),
                    actionTime = sessionConfig.actionTime,
                    pauseSeconds = sessionConfig.pauseSeconds.takeIf { it > 0 },
                    earlyFinishSecondsRemaining = calculateDilationRemainingSeconds(),
                    depthCm = currentPhaseDepth
                )
            }
            is SessionState.DepthInput -> {
                // Dilation already finished; save the phase without depth (not yet entered)
                val phase = activePhases[currentPhaseIndex]
                PhaseData(
                    size = phase,
                    ttdSeconds = lastTtdSeconds,
                    dilationMinutes = currentDilationMinutes(),
                    actionTime = sessionConfig.actionTime,
                    pauseSeconds = sessionConfig.pauseSeconds.takeIf { it > 0 },
                    earlyFinishSecondsRemaining = earlyFinishSecondsRemaining,
                    depthCm = null
                )
            }
            else -> null  // TTD phase not complete — only save already-finished phases
        }

        saveSessionCheckpoint(partialPhase)
        storage.clearActiveSessionSnapshot()
        sessions = storage.loadSessions()
        stats = recomputeStats()

        stopService()
        resetSessionState()
        currentScreen = AppScreen.Home
        refreshWidgetAndReminder()
    }

    private fun stopService() {
        detachFromService()
        getApplication<Application>().stopService(Intent(getApplication(), TimerService::class.java))
    }

    private fun resetSessionState() {
        sessionState = SessionState.Idle
        completedPhases.clear()
        currentPhaseIndex = 0
        ttdStartTime = 0L
        ttdAccumulatedMs = 0L
        ttdRunning = false
        ttdSeconds = 0L
        dilationTotalSeconds = 0
        dilationStartTime = 0L
        dilationAccumulatedMs = 0L
        dilationRemainingSeconds = 0
        actionRemainingSeconds = sessionConfig.actionTime
        dilationPaused = false
        inActionPause = false
        actionPauseRemainingSeconds = 0
        earlyFinishSecondsRemaining = null
        currentPhaseDepth = null
        pendingTagIds = emptyList()
        pendingNote   = ""
    }

    private fun saveSessionSnapshot() {
        if (sessionState == SessionState.Idle) return

        val stateType = when (sessionState) {
            is SessionState.TTD -> "TTD"
            is SessionState.DepthInput -> "DEPTH_INPUT"
            is SessionState.Dilation -> "DILATION"
            is SessionState.TagNoteInput -> "TAG_NOTE_INPUT"
            else -> return
        }

        // TagNoteInput: all phases done, currentPhaseIndex is past end — use last phase
        val phase = if (sessionState is SessionState.TagNoteInput) {
            activePhases.lastOrNull() ?: return
        } else {
            activePhases.getOrNull(currentPhaseIndex) ?: return
        }

        val ttdElapsedMs = ttdAccumulatedMs +
            if (ttdRunning) SystemClock.elapsedRealtime() - ttdStartTime else 0L

        val dilationElapsedMs = dilationAccumulatedMs +
            if (!dilationPaused && sessionState is SessionState.Dilation)
                SystemClock.elapsedRealtime() - dilationStartTime
            else 0L

        storage.saveActiveSessionSnapshot(ActiveSessionSnapshot(
            sessionId = sessionId,
            sessionConfig = sessionConfig,
            completedPhases = completedPhases.toList(),
            currentPhaseIndex = currentPhaseIndex,
            stateType = stateType,
            currentPhaseSize = phase,
            sessionStartWallClock = sessionStartTime,
            saveWallClock = System.currentTimeMillis(),
            ttdElapsedMs = ttdElapsedMs,
            ttdRunning = ttdRunning,
            lastTtdSeconds = lastTtdSeconds,
            dilationTotalSeconds = dilationTotalSeconds,
            dilationElapsedMs = dilationElapsedMs,
            dilationPaused = dilationPaused,
            earlyFinishSecondsRemaining = earlyFinishSecondsRemaining,
            currentPhaseDepth = currentPhaseDepth,
            sessionEndWallClock = if (sessionState is SessionState.DepthInput || sessionState is SessionState.TagNoteInput) sessionEndTime else 0L,
            activePhases = activePhases
        ))
    }

    fun resumeSession() {
        val snapshot = pendingResume ?: return
        pendingResume = null

        sessionId = snapshot.sessionId
        sessionConfig = snapshot.sessionConfig
        sessionStartTime = snapshot.sessionStartWallClock
        currentPhaseIndex = snapshot.currentPhaseIndex
        completedPhases.clear()
        completedPhases.addAll(snapshot.completedPhases)
        // Gson leaves the list null for snapshots saved before it existed.
        @Suppress("SENSELESS_COMPARISON")
        activePhases = if (snapshot.activePhases != null) snapshot.activePhases
                       else sessionConfig.getActivePhases(customSizes.map { it.id })

        startTimerService()

        currentScreen = AppScreen.ActiveSession(sessionConfig)

        val phase = activePhases.getOrNull(currentPhaseIndex)
            ?: run { discardInterruptedSession(); return }

        when (snapshot.stateType) {
            "TTD" -> {
                sessionState = SessionState.TTD(phase)
                ttdAccumulatedMs = snapshot.ttdElapsedMs
                ttdStartTime = 0L
                ttdRunning = false
                ttdSeconds = snapshot.ttdElapsedMs / 1000
                sessionEndTime = 0L
                earlyFinishSecondsRemaining = null
                currentPhaseDepth = null
                if (sessionConfig.recordDepth) {
                    currentDepthInput = storage.getLastDepthForSize(phase)
                }
            }

            "DEPTH_INPUT" -> {
                lastTtdSeconds = snapshot.lastTtdSeconds
                sessionEndTime = if (snapshot.sessionEndWallClock > 0)
                    snapshot.sessionEndWallClock else System.currentTimeMillis()
                sessionState = SessionState.DepthInput(phase)
                if (sessionConfig.recordDepth) {
                    currentDepthInput = storage.getLastDepthForSize(phase)
                }
            }

            "TAG_NOTE_INPUT" -> {
                sessionEndTime = if (snapshot.sessionEndWallClock > 0)
                    snapshot.sessionEndWallClock else System.currentTimeMillis()
                finishSession()
                return
            }

            "DILATION" -> {
                lastTtdSeconds = snapshot.lastTtdSeconds
                dilationTotalSeconds = snapshot.dilationTotalSeconds
                earlyFinishSecondsRemaining = snapshot.earlyFinishSecondsRemaining
                currentPhaseDepth = snapshot.currentPhaseDepth
                sessionEndTime = 0L

                val timeSinceSave = System.currentTimeMillis() - snapshot.saveWallClock
                val adjustedElapsedMs = if (snapshot.dilationPaused)
                    snapshot.dilationElapsedMs
                else
                    snapshot.dilationElapsedMs + timeSinceSave

                if (adjustedElapsedMs >= snapshot.dilationTotalSeconds * 1000L) {
                    // Dilation finished while app was down — fast-forward to completion
                    dilationAccumulatedMs = snapshot.dilationTotalSeconds * 1000L
                    dilationStartTime = SystemClock.elapsedRealtime()
                    dilationPaused = false
                    sessionState = SessionState.Dilation(phase, DilationAction.PUSH)
                    updateTimeDisplays()
                    finishDilation()
                    return
                }

                dilationAccumulatedMs = adjustedElapsedMs
                dilationStartTime = SystemClock.elapsedRealtime()
                dilationPaused = snapshot.dilationPaused

                val actionIdx = if (sessionConfig.actionTime > 0)
                    (adjustedElapsedMs / 1000).toInt() / sessionConfig.actionTime
                else 0
                val action = if (actionIdx % 2 == 0) DilationAction.PUSH else DilationAction.SWIRL
                sessionState = SessionState.Dilation(phase, action)
                lastNotifiedActionIndex = actionIdx

                updateTimeDisplays()
                startDilationTimer(isResume = true)
            }
        }

        saveSessionSnapshot()
    }

    fun discardInterruptedSession() {
        storage.clearActiveSessionSnapshot()
        pendingResume = null
    }

    override fun onCleared() {
        if (sessionState !is SessionState.Idle) {
            saveSessionSnapshot()
        }
        super.onCleared()
        ttdJob?.cancel()
        dilationJob?.cancel()
        detachFromService()
    }
}
