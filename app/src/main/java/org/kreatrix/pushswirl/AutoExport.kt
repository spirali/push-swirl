package org.kreatrix.pushswirl

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val DAY_MS = 24 * 60 * 60 * 1000L

/** How often automatic export may run. It only ever runs when data changed since the last export. */
enum class AutoExportInterval(val label: String, val millis: Long) {
    EVERY_CHANGE("After every change", 0L),
    DAILY("Daily", DAY_MS),
    EVERY_3_DAYS("Every 3 days", 3 * DAY_MS),
    WEEKLY("Weekly", 7 * DAY_MS)
}

data class AutoExportStatus(
    /** Tree URI of the chosen folder; null when automatic export is off. */
    val folderUri: String? = null,
    val folderName: String? = null,
    val interval: AutoExportInterval = AutoExportInterval.DAILY,
    val lastSuccess: Long? = null,
    /** Why the last attempt failed; null when it succeeded (or none was made yet). */
    val lastError: String? = null,
    /** Data changed since the last successful export. */
    val pending: Boolean = false,
    val running: Boolean = false
) {
    val enabled: Boolean get() = folderUri != null
}

/**
 * Automatic export: writes the regular JSON export (same file as Import/Export → Export) into a
 * folder the user picked, so a folder synced by Drive, Nextcloud, Syncthing... keeps a copy off
 * the phone. Runs at most once per [AutoExportInterval] and only when data changed, never during
 * a running session, and keeps the newest [KEEP_FILES] of its own files in the folder.
 *
 * Its state lives in its own prefs file, which the backup rules leave out: a folder grant is
 * only valid on the device it was given on.
 */
object AutoExport {
    const val KEEP_FILES = 10
    const val ACTION_RUN = "org.kreatrix.pushswirl.AUTO_EXPORT"
    internal const val FILE_PREFIX = "pushswirl_auto_"
    private const val TAG = "AutoExport"
    private const val PREFS = "pushswirl_auto_export"
    private const val KEY_FOLDER = "folder_uri"
    private const val KEY_FOLDER_NAME = "folder_name"
    private const val KEY_INTERVAL = "interval"
    private const val KEY_LAST_SUCCESS = "last_success"
    private const val KEY_LAST_ERROR = "last_error"
    // Changes are counted rather than flagged, so a change made while an export is being written
    // is not lost when that export marks itself done.
    private const val KEY_CHANGES = "change_count"
    private const val KEY_EXPORTED = "exported_change_count"
    /** A failure notification is up for the current run of failures; reset by a success. */
    private const val KEY_FAILURE_NOTIFIED = "failure_notified"
    private const val CHANNEL_ID = "pushswirl_backup"
    /** App-wide notification ids: 1 timer, 2 session reminder, 3 session interrupted. */
    private const val FAILURE_NOTIFICATION_ID = 4

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val _status = MutableStateFlow(AutoExportStatus())
    val status: StateFlow<AutoExportStatus> = _status

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Loads the current status into [status]; call once at startup. */
    fun init(context: Context) = publish(context)

    /** Called by SessionStorage whenever exported data (sessions, tags, milestones, sizes, Day 0) is written. */
    fun markChanged(context: Context) {
        synchronized(this) {
            val p = prefs(context)
            p.edit().putLong(KEY_CHANGES, p.getLong(KEY_CHANGES, 0) + 1).apply()
        }
        if (_status.value.enabled && !_status.value.pending) publish(context)
    }

    /** Exports if automatic export is on, data changed and the interval has passed; otherwise arms the alarm. */
    fun runIfDue(context: Context): Job {
        val app = context.applicationContext
        return scope.launch { mutex.withLock { runIfDueLocked(app) } }
    }

    /** Exports now, regardless of interval and changes ("Export now"). */
    fun exportNow(context: Context): Job {
        val app = context.applicationContext
        return scope.launch { mutex.withLock { export(app, automatic = false) } }
    }

    /**
     * Starts exporting to [treeUri], whose persistable read/write grant the caller has just taken.
     * The grant on the previous folder is released. Exports right away.
     */
    fun setFolder(context: Context, treeUri: Uri) {
        val app = context.applicationContext
        val p = prefs(app)
        val old = p.getString(KEY_FOLDER, null)
        if (old != null && old != treeUri.toString()) releaseGrant(app, old)
        clearFailureNotification(app)
        p.edit()
            .putString(KEY_FOLDER, treeUri.toString())
            .putString(KEY_FOLDER_NAME, folderDisplayName(app, treeUri))
            .remove(KEY_LAST_ERROR)
            .remove(KEY_LAST_SUCCESS)
            // Nothing is in the new folder yet, so everything counts as not exported.
            .putLong(KEY_EXPORTED, -1)
            .apply()
        publish(app)
        exportNow(app)
    }

    /** Turns automatic export off and gives the folder grant back. Files already written stay. */
    fun disable(context: Context) {
        val app = context.applicationContext
        prefs(app).getString(KEY_FOLDER, null)?.let { releaseGrant(app, it) }
        prefs(app).edit()
            .remove(KEY_FOLDER).remove(KEY_FOLDER_NAME).remove(KEY_LAST_ERROR).remove(KEY_LAST_SUCCESS)
            .apply()
        cancelAlarm(app)
        clearFailureNotification(app)
        publish(app)
    }

    fun setInterval(context: Context, interval: AutoExportInterval) {
        prefs(context).edit().putString(KEY_INTERVAL, interval.name).apply()
        publish(context)
        runIfDue(context)
    }

    private fun runIfDueLocked(context: Context) {
        val p = prefs(context)
        if (p.getString(KEY_FOLDER, null) == null) return
        if (p.getLong(KEY_CHANGES, 0) == p.getLong(KEY_EXPORTED, 0)) return
        // Mid-session data is a partial session; finishing or cancelling the session runs this again.
        if (SessionStorage(context).loadActiveSessionSnapshot() != null) return
        val now = System.currentTimeMillis()
        val dueAt = nextExportTime(p.getLong(KEY_LAST_SUCCESS, 0), interval(context), now)
        if (dueAt > now) {
            scheduleAlarm(context, dueAt)
            return
        }
        export(context, automatic = true)
    }

    /**
     * Writes one export. [automatic] exports report a failure with a notification, since nobody
     * is watching; "Export now" shows it on the Backup screen the user is looking at.
     */
    private fun export(context: Context, automatic: Boolean) {
        val p = prefs(context)
        val folder = p.getString(KEY_FOLDER, null) ?: return
        _status.value = _status.value.copy(running = true)
        val changesAtStart = p.getLong(KEY_CHANGES, 0)
        try {
            val tree = Uri.parse(folder)
            if (!hasWriteGrant(context, tree)) {
                throw IOException("The folder is no longer accessible. Choose it again.")
            }
            val json = SessionStorage(context).exportSessionsToJson()
            writeFile(context, tree, autoExportFileName(Date()), json)
            pruneOldFiles(context, tree)
            p.edit()
                .putLong(KEY_LAST_SUCCESS, System.currentTimeMillis())
                .putLong(KEY_EXPORTED, changesAtStart)
                .remove(KEY_LAST_ERROR)
                .apply()
            cancelAlarm(context)
            clearFailureNotification(context)
        } catch (e: Exception) {
            Log.w(TAG, "Automatic export failed", e)
            val message = e.message ?: e.javaClass.simpleName
            p.edit().putString(KEY_LAST_ERROR, message).apply()
            if (automatic) notifyFailure(context, message)
        } finally {
            publish(context)
        }
    }

    private fun writeFile(context: Context, tree: Uri, name: String, json: String) {
        val resolver = context.contentResolver
        val doc = DocumentsContract.createDocument(resolver, folderDocumentUri(tree), "application/json", name)
            ?: throw IOException("Could not create a file in the folder")
        try {
            val out = resolver.openOutputStream(doc, "w") ?: throw IOException("Could not write to the folder")
            out.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        } catch (e: Exception) {
            // Do not leave a half-written export behind to be mistaken for a good one.
            try {
                DocumentsContract.deleteDocument(resolver, doc)
            } catch (cleanup: Exception) {
                Log.w(TAG, "Could not delete the half-written export", cleanup)
            }
            throw e
        }
    }

    /** Deletes this feature's own files beyond the newest [KEEP_FILES]; never touches other files. */
    private fun pruneOldFiles(context: Context, tree: Uri) {
        val resolver = context.contentResolver
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val files = mutableMapOf<String, String>() // name -> document id
        resolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) files[c.getString(1) ?: continue] = c.getString(0)
        }
        for (name in autoExportFilesToDelete(files.keys, KEEP_FILES)) {
            try {
                DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, files.getValue(name)))
            } catch (e: Exception) {
                Log.w(TAG, "Could not delete old export $name", e)
            }
        }
    }

    /** Once per run of failures: an "after every change" export failing at every session must not nag. */
    private fun notifyFailure(context: Context, message: String) {
        val p = prefs(context)
        if (p.getBoolean(KEY_FAILURE_NOTIFIED, false)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Backup", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "Tells you when automatic export fails" }
        )
        val open = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_SETTINGS_SECTION, SETTINGS_SECTION_BACKUP)
        }
        val sentence = message.trim().let { if (it.endsWith(".")) it else "$it." }
        val text = "$sentence Your data is not being backed up."
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("Automatic export failed")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_notification)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context, FAILURE_NOTIFICATION_ID, open,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()
        // Without notification permission this posts nothing; the Backup screen still shows the error.
        manager.notify(FAILURE_NOTIFICATION_ID, notification)
        p.edit().putBoolean(KEY_FAILURE_NOTIFIED, true).apply()
    }

    private fun clearFailureNotification(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(FAILURE_NOTIFICATION_ID)
        prefs(context).edit().remove(KEY_FAILURE_NOTIFIED).apply()
    }

    private fun folderDocumentUri(tree: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    private fun folderDisplayName(context: Context, tree: Uri): String? =
        try {
            context.contentResolver.query(
                folderDocumentUri(tree), arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (e: Exception) {
            null
        }

    private fun hasWriteGrant(context: Context, tree: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }

    private fun releaseGrant(context: Context, uri: String) {
        try {
            context.contentResolver.releasePersistableUriPermission(
                Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            // Grant already gone.
        }
    }

    private fun interval(context: Context): AutoExportInterval =
        prefs(context).getString(KEY_INTERVAL, null)
            ?.let { name -> AutoExportInterval.entries.firstOrNull { it.name == name } }
            ?: AutoExportInterval.DAILY

    private fun publish(context: Context) {
        val p = prefs(context)
        _status.value = AutoExportStatus(
            folderUri = p.getString(KEY_FOLDER, null),
            folderName = p.getString(KEY_FOLDER_NAME, null),
            interval = interval(context),
            lastSuccess = p.getLong(KEY_LAST_SUCCESS, 0).takeIf { it > 0 },
            lastError = p.getString(KEY_LAST_ERROR, null),
            pending = p.getLong(KEY_CHANGES, 0) != p.getLong(KEY_EXPORTED, 0),
            running = false
        )
    }

    private fun alarmIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, 0,
            Intent(context, AutoExportReceiver::class.java).setAction(ACTION_RUN),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    /** Inexact on purpose: a backup a little late is fine, and needs no exact-alarm permission. */
    private fun scheduleAlarm(context: Context, at: Long) {
        context.getSystemService(AlarmManager::class.java)?.set(AlarmManager.RTC, at, alarmIntent(context))
    }

    private fun cancelAlarm(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(alarmIntent(context))
    }
}

/** "pushswirl_auto_2026-12-20_184205.json": sorts by time as plain text. */
internal fun autoExportFileName(at: Date): String =
    AutoExport.FILE_PREFIX + SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(at) + ".json"

/** Which of [names] to delete so that only the newest [keep] automatic exports remain. */
internal fun autoExportFilesToDelete(names: Collection<String>, keep: Int): List<String> =
    names.filter { it.startsWith(AutoExport.FILE_PREFIX) && it.endsWith(".json") }
        .sortedDescending()
        .drop(keep)

/**
 * When the next export may run: [lastSuccess] + [interval], or right away when there was none.
 * A last export "in the future" (clock moved back) does not block exports.
 */
internal fun nextExportTime(lastSuccess: Long, interval: AutoExportInterval, now: Long): Long =
    if (lastSuccess <= 0 || lastSuccess > now) now else lastSuccess + interval.millis

/** Runs a due export from its alarm, and re-arms it after a reboot or app update (alarms do not survive those). */
class AutoExportReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AutoExport.ACTION_RUN, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val pending = goAsync()
                AutoExport.runIfDue(context).invokeOnCompletion { pending.finish() }
            }
        }
    }
}
