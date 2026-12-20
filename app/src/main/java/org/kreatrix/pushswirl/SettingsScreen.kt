package org.kreatrix.pushswirl

import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Title of Settings → Backup; also how other screens and notifications ask to open it. */
const val SETTINGS_SECTION_BACKUP = "Backup"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(viewModel: SessionViewModel) {
    val isWideScreen = LocalIsWideScreen.current
    // Planning first, then setting up a session, what happens during it and after it, then the
    // app as a whole and its data. Sections are dispatched by title, so this list alone sets the order.
    val sectionTitles = listOf(
        "Progress", "Countdown",
        "Sizes", "Custom times",
        "Sounds",
        "Tags",
        "App",
        SETTINGS_SECTION_BACKUP
    )

    // Seeded once, not keyed on the saved value: the fields save as you type, and re-deriving them
    // from the total would reformat them mid-edit (a cleared field snapping back to "0").
    val intervalMinutesTotal = viewModel.countdownIntervalMinutes
    var daysText by remember { mutableStateOf((intervalMinutesTotal / (24 * 60)).toString()) }
    var hoursText by remember { mutableStateOf((intervalMinutesTotal % (24 * 60) / 60).toString()) }
    var minutesText by remember { mutableStateOf((intervalMinutesTotal % 60).toString()) }
    // null = show the section list (phone only); wide screens always render a section.
    var selectedTab by remember { mutableStateOf<Int?>(null) }

    // Opened at a given section from outside (e.g. the export failure notification).
    LaunchedEffect(viewModel.pendingSettingsSection) {
        val wanted = viewModel.pendingSettingsSection ?: return@LaunchedEffect
        sectionTitles.indexOf(wanted).takeIf { it >= 0 }?.let { selectedTab = it }
        viewModel.pendingSettingsSection = null
    }

    // On phones a Back returns from an open section to the list before leaving Settings.
    val sectionOpen = !isWideScreen && selectedTab != null
    BackHandler {
        if (sectionOpen) selectedTab = null
        else viewModel.navigateTo(AppScreen.Home)
    }

    // Taken literally (30 h = 1 d 6 h); an all-zero interval is ignored and the previous one kept.
    fun commitInterval() {
        val d = daysText.toIntOrNull() ?: 0
        val h = hoursText.toIntOrNull() ?: 0
        val m = minutesText.toIntOrNull() ?: 0
        val total = (d * 24 + h) * 60 + m
        if (total > 0) viewModel.updateCountdownIntervalMinutes(total)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (sectionOpen) sectionTitles[selectedTab!!] else "Settings",
                        fontWeight = FontWeight.Bold
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = MaterialTheme.colorScheme.onPrimary
                ),
                navigationIcon = {
                    TextButton(onClick = {
                        if (sectionOpen) selectedTab = null
                        else viewModel.navigateTo(AppScreen.Home)
                    }) {
                        Text("Back", color = MaterialTheme.colorScheme.onPrimary)
                    }
                }
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            @Composable
            fun TabContent(section: Int) {
                when (sectionTitles[section]) {
                    "Progress" -> Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        var showDay0Picker by remember { mutableStateOf(false) }
                        var showMilestonePicker by remember { mutableStateOf(false) }
                        var pendingMilestoneDate by remember { mutableStateOf<Long?>(null) }
                        var pendingComment by remember { mutableStateOf("") }
                        var editingMilestone by remember { mutableStateOf<Milestone?>(null) }
                        var editingComment by remember { mutableStateOf("") }
                        val day0Date = viewModel.day0Date
                        val dateFormat = remember { SimpleDateFormat("MMM d, yyyy", Locale.getDefault()) }

                        if (day0Date == null) {
                            Button(
                                onClick = { showDay0Picker = true },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Set Day 0", fontSize = 16.sp)
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                "Day when it all started",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        } else {
                            Text(
                                text = buildAnnotatedString {
                                    withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))) {
                                        append("Day 0: ")
                                    }
                                    withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary)) {
                                        append(dateFormat.format(Date(day0Date)))
                                    }
                                },
                                fontSize = 32.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedButton(onClick = { showDay0Picker = true }) {
                                    Text("Select date")
                                }
                                OutlinedButton(onClick = { viewModel.updateDay0Date(null) }) {
                                    Text("Forget date")
                                }
                            }

                            Spacer(modifier = Modifier.height(32.dp))
                            HorizontalDivider()
                            Spacer(modifier = Modifier.height(24.dp))

                            Text(
                                text = "Milestones",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(bottom = 12.dp)
                            )

                            viewModel.milestones.forEach { milestone ->
                                val dayNumber = ((milestone.date - day0Date) / (1000L * 60 * 60 * 24)).toInt()
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = buildAnnotatedString {
                                                withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))) {
                                                    append("Day $dayNumber: ")
                                                }
                                                withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurface)) {
                                                    append(dateFormat.format(Date(milestone.date)))
                                                }
                                            },
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                        if (milestone.comment.isNotBlank()) {
                                            Text(
                                                text = milestone.comment,
                                                fontSize = 13.sp,
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                            )
                                        }
                                    }
                                    TextButton(onClick = {
                                        editingMilestone = milestone
                                        editingComment = milestone.comment
                                    }) {
                                        Text("Edit")
                                    }
                                    TextButton(onClick = { viewModel.removeMilestone(milestone) }) {
                                        Text("Remove", color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = { showMilestonePicker = true },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Add milestone")
                            }
                        }

                        if (showDay0Picker) {
                            Day0PickerDialog(viewModel, onDismiss = { showDay0Picker = false })
                        }

                        if (showMilestonePicker) {
                            val datePickerState = rememberDatePickerState(
                                initialSelectedDateMillis = System.currentTimeMillis()
                            )
                            DatePickerDialog(
                                onDismissRequest = { showMilestonePicker = false },
                                confirmButton = {
                                    TextButton(onClick = {
                                        datePickerState.selectedDateMillis?.let {
                                            pendingMilestoneDate = utcMidnightToLocalMidnight(it)
                                            pendingComment = ""
                                        }
                                        showMilestonePicker = false
                                    }) { Text("Next") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showMilestonePicker = false }) { Text("Cancel") }
                                }
                            ) {
                                DatePicker(state = datePickerState)
                            }
                        }

                        if (pendingMilestoneDate != null) {
                            AlertDialog(
                                onDismissRequest = { pendingMilestoneDate = null },
                                title = { Text("Add comment") },
                                text = {
                                    OutlinedTextField(
                                        value = pendingComment,
                                        onValueChange = { pendingComment = it },
                                        label = { Text("Comment (optional)") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        viewModel.addMilestone(Milestone(pendingMilestoneDate!!, pendingComment.trim()))
                                        pendingMilestoneDate = null
                                    }) { Text("Add") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingMilestoneDate = null }) { Text("Cancel") }
                                }
                            )
                        }

                        if (editingMilestone != null) {
                            AlertDialog(
                                onDismissRequest = { editingMilestone = null },
                                title = { Text("Edit comment") },
                                text = {
                                    OutlinedTextField(
                                        value = editingComment,
                                        onValueChange = { editingComment = it },
                                        label = { Text("Comment (optional)") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        viewModel.updateMilestoneComment(editingMilestone!!, editingComment.trim())
                                        editingMilestone = null
                                    }) { Text("Save") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { editingMilestone = null }) { Text("Cancel") }
                                }
                            )
                        }
                    }

                    "Countdown" -> Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Count down from last session", fontSize = 16.sp)
                                Text(
                                    "Show a countdown on the home screen based on your last session",
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                )
                            }
                            Checkbox(
                                checked = viewModel.countdownEnabled,
                                onCheckedChange = { viewModel.updateCountdownEnabled(it) }
                            )
                        }

                        if (viewModel.countdownEnabled) {
                            Spacer(modifier = Modifier.height(16.dp))
                            Text("Interval", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                // No unit suffixes: three fields in a row leave no room for them on a phone.
                                OutlinedTextField(
                                    value = daysText,
                                    onValueChange = { daysText = it.filter { c -> c.isDigit() }.take(2); commitInterval() },
                                    label = { Text("Days") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = hoursText,
                                    onValueChange = { hoursText = it.filter { c -> c.isDigit() }.take(2); commitInterval() },
                                    label = { Text("Hours") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = minutesText,
                                    onValueChange = { minutesText = it.filter { c -> c.isDigit() }.take(2); commitInterval() },
                                    label = { Text("Minutes") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                            }

                            Spacer(modifier = Modifier.height(20.dp))
                            HorizontalDivider()
                            Spacer(modifier = Modifier.height(16.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Reminder notification", fontSize = 16.sp)
                                    Text(
                                        "Notify you shortly before the next session is due",
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                    )
                                }
                                Checkbox(
                                    checked = viewModel.reminderEnabled,
                                    onCheckedChange = { viewModel.updateReminderEnabled(it) }
                                )
                            }

                            if (viewModel.reminderEnabled) {
                                Spacer(modifier = Modifier.height(8.dp))
                                var reminderText by remember {
                                    mutableStateOf(viewModel.reminderMinutesBefore.toString())
                                }
                                val reminderMinutes = reminderText.toIntOrNull()
                                OutlinedTextField(
                                    value = reminderText,
                                    onValueChange = { input ->
                                        reminderText = input.filter { c -> c.isDigit() }.take(3)
                                        // Out-of-range input is flagged but not saved.
                                        reminderText.toIntOrNull()
                                            ?.takeIf { it in MIN_REMINDER_MINUTES..MAX_REMINDER_MINUTES }
                                            ?.let { viewModel.updateReminderMinutesBefore(it) }
                                    },
                                    label = { Text("Notify before") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    isError = reminderMinutes == null ||
                                        reminderMinutes !in MIN_REMINDER_MINUTES..MAX_REMINDER_MINUTES,
                                    supportingText = {
                                        Text("$MIN_REMINDER_MINUTES-$MAX_REMINDER_MINUTES minutes before the session")
                                    },
                                    trailingIcon = { Text("min", fontSize = 14.sp) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }

                    "Sizes" -> SizesTabContent(viewModel)

                    "Custom times" -> CustomTimesTabContent(viewModel)

                    "Tags" -> TagsTabContent(viewModel)

                    "App" -> Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = "Appearance",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(bottom = 12.dp)
                        )

                        Text("Theme", fontSize = 16.sp)
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(ThemeMode.AUTO to "Auto", ThemeMode.LIGHT to "Light", ThemeMode.DARK to "Dark")
                                .forEach { (mode, label) ->
                                    FilterChip(
                                        selected = viewModel.themeMode == mode,
                                        onClick = { viewModel.updateThemeMode(mode) },
                                        label = { Text(label) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                        ),
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                        }

                        Spacer(modifier = Modifier.height(16.dp))
                        Text("Depth unit", fontSize = 16.sp)
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(DepthUnit.CM to "Centimeters (cm)", DepthUnit.INCH to "Inches (in)")
                                .forEach { (unit, label) ->
                                    FilterChip(
                                        selected = viewModel.depthUnit == unit,
                                        onClick = { viewModel.updateDepthUnit(unit) },
                                        label = { Text(label) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                        ),
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                        }

                        Spacer(modifier = Modifier.height(24.dp))
                        HorizontalDivider()
                        Spacer(modifier = Modifier.height(24.dp))

                        Text(
                            text = "Session",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Keep screen on", fontSize = 16.sp)
                                Text(
                                    "Prevent screen from turning off during active session",
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                )
                            }
                            Checkbox(
                                checked = viewModel.keepScreenOn,
                                onCheckedChange = { viewModel.updateKeepScreenOn(it) }
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Keep CPU awake", fontSize = 16.sp)
                                Text(
                                    "Hold a wake lock during active session to prevent timers from freezing when the screen is off",
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                )
                            }
                            Checkbox(
                                checked = viewModel.wakeLockEnabled,
                                onCheckedChange = { viewModel.updateWakeLockEnabled(it) }
                            )
                        }
                    }
                    "Sounds" -> SoundsTabContent(viewModel)
                    SETTINGS_SECTION_BACKUP -> BackupTabContent()
                }
            }

            if (isWideScreen) {
                // In landscape on a phone the sections do not all fit: the list scrolls, fades at
                // an edge with more beyond it, and brings the selected section into view.
                val railState = rememberLazyListState()
                val selected = selectedTab ?: 0
                LaunchedEffect(selected) {
                    val info = railState.layoutInfo
                    val item = info.visibleItemsInfo.firstOrNull { it.index == selected }
                    val fullyVisible = item != null && item.offset >= info.viewportStartOffset &&
                        item.offset + item.size <= info.viewportEndOffset
                    if (!fullyVisible) railState.animateScrollToItem(selected)
                }
                Row(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = railState,
                        contentPadding = PaddingValues(vertical = 8.dp),
                        modifier = Modifier
                            .width(180.dp)
                            .fillMaxHeight()
                            .scrollFadeEdges({ railState.canScrollBackward }, { railState.canScrollForward })
                    ) {
                        itemsIndexed(sectionTitles) { i, title ->
                            NavigationDrawerItem(
                                label = { Text(title) },
                                selected = selected == i,
                                onClick = { selectedTab = i },
                                modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(1.dp)
                            .background(MaterialTheme.colorScheme.outlineVariant)
                    )
                    Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        TabContent(selectedTab ?: 0)
                    }
                }
            } else {
                val openSection = selectedTab
                if (openSection == null) {
                    val listScroll = rememberScrollState()
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .scrollFadeEdges({ listScroll.canScrollBackward }, { listScroll.canScrollForward })
                            .verticalScroll(listScroll)
                    ) {
                        sectionTitles.forEachIndexed { i, title ->
                            ListItem(
                                onClick = { selectedTab = i },
                                trailingContent = {
                                    Icon(
                                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                        contentDescription = null
                                    )
                                }
                            ) { Text(title) }
                            HorizontalDivider()
                        }
                    }
                } else {
                    TabContent(openSection)
                }
            }
        }
    }
}

/**
 * Settings → Backup: automatic export of the regular export file into a folder the user picks.
 * State lives in [AutoExport], not the ViewModel: exports also run from its alarm with no UI.
 */
@Composable
private fun BackupTabContent() {
    val context = LocalContext.current
    val status by AutoExport.status.collectAsState()
    val dateFormat = remember { SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault()) }
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            // Without a lasting grant, exports would fail after a restart; the status will say so.
        }
        AutoExport.setFolder(context, uri)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text(
            text = "Automatic export",
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        Text(
            "Saves an export file to a folder you choose. Pick a folder that Google Drive, " +
                "Nextcloud or a similar app syncs to keep a copy off this phone.",
            fontSize = 13.sp,
            color = muted
        )

        Spacer(modifier = Modifier.height(16.dp))
        Text("Folder", fontSize = 16.sp)
        Text(
            if (status.enabled) status.folderName ?: "Chosen folder" else "Off: no folder chosen",
            fontSize = 14.sp,
            color = if (status.enabled) MaterialTheme.colorScheme.primary else muted
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { folderPicker.launch(null) }) {
                Text(if (status.enabled) "Change folder" else "Choose folder")
            }
            if (status.enabled) {
                OutlinedButton(onClick = { AutoExport.disable(context) }) { Text("Turn off") }
            }
        }

        if (status.enabled) {
            Spacer(modifier = Modifier.height(24.dp))
            Text("How often", fontSize = 16.sp)
            Text(
                "Only when something changed since the last export, and never during a session.",
                fontSize = 13.sp,
                color = muted
            )
            Spacer(modifier = Modifier.height(4.dp))
            AutoExportInterval.entries.forEach { interval ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { AutoExport.setInterval(context, interval) },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = status.interval == interval,
                        onClick = { AutoExport.setInterval(context, interval) }
                    )
                    Text(interval.label, fontSize = 15.sp)
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text("Status", fontSize = 16.sp)
            Text(
                when {
                    status.running -> "Exporting…"
                    status.lastSuccess != null -> "Last export: ${dateFormat.format(Date(status.lastSuccess!!))}"
                    else -> "Not exported yet"
                },
                fontSize = 14.sp
            )
            status.lastError?.let {
                Text("Last attempt failed: $it", fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
            }
            if (status.pending && !status.running) {
                Text("Changes not exported yet", fontSize = 13.sp, color = muted)
            }
            Text(
                "Keeps the ${AutoExport.KEEP_FILES} newest files; older ones are deleted. " +
                    "Restore one with Import / Export → Import.",
                fontSize = 13.sp,
                color = muted
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = { AutoExport.exportNow(context) },
                enabled = !status.running
            ) { Text("Export now") }
        }
    }
}

@Composable
private fun SoundsTabContent(viewModel: SessionViewModel) {
    val context = LocalContext.current
    val settings = viewModel.notificationSettings

    var pendingSound by remember { mutableStateOf<AppSound?>(null) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            player?.release()
            player = null
        }
    }

    // Persisted grants are per-URI, so keep one that another cue still uses.
    fun releasePermission(uriStr: String?, replacingSlot: AppSound) {
        uriStr ?: return
        if (AppSound.entries.any { it != replacingSlot && settings.customUriFor(it) == uriStr }) return
        try {
            context.contentResolver.releasePersistableUriPermission(
                Uri.parse(uriStr), Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            // Grant was already gone; nothing to release.
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val sound = pendingSound
        pendingSound = null
        if (uri != null && sound != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: SecurityException) {
                // Provider doesn't offer persistable grants; the URI still works for this session.
            }
            // Release the previously-held grant for this slot, if any, before replacing it.
            // Skip when re-picking the same file: releasing would drop the grant just taken.
            settings.customUriFor(sound)?.takeIf { it != uri.toString() }?.let { releasePermission(it, sound) }
            viewModel.updateNotificationSettings(settings.withCustomUri(sound, uri.toString()))
        }
    }

    fun play(sound: AppSound) {
        player?.release()
        player = playAppSoundPreview(context, sound, viewModel.notificationSettings)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text(
            text = "Sounds",
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 12.dp)
        )

        AppSound.entries.forEachIndexed { index, sound ->
            val isCustom = settings.customUriFor(sound) != null
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
            ) {
                Text(sound.label, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                Text(
                    text = if (isCustom) "Custom sound" else "Default sound",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { play(sound) }) { Text("Play") }
                    OutlinedButton(onClick = {
                        pendingSound = sound
                        picker.launch(arrayOf("audio/*"))
                    }) { Text("Set own sound") }
                    TextButton(
                        onClick = {
                            releasePermission(settings.customUriFor(sound), sound)
                            viewModel.updateNotificationSettings(settings.withCustomUri(sound, null))
                        },
                        enabled = isCustom
                    ) { Text("Reset") }
                }
            }
            if (index < AppSound.entries.lastIndex) HorizontalDivider()
        }
    }
}

/**
 * Lets the user pick the custom (rightmost) duration offered per phase size in
 * New Session -> Phases. Values are 1..99 minutes so the chip label stays two digits.
 */
@Composable
private fun CustomTimesTabContent(viewModel: SessionViewModel) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text(
            "Custom duration offered for each phase in New Session, next to the 5/10/15 minute options.",
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
        )
        Spacer(modifier = Modifier.height(16.dp))

        val phases = viewModel.allSizes.map { it.id to it.label }
        phases.forEach { (size, label) ->
            var text by remember(size) {
                mutableStateOf(viewModel.customPhaseTimes.forSize(size).toString())
            }
            val entered = text.toIntOrNull()
            val valid = entered != null && entered in MIN_CUSTOM_PHASE_MINUTES..MAX_CUSTOM_PHASE_MINUTES
            OutlinedTextField(
                value = text,
                onValueChange = { input ->
                    text = input.filter { it.isDigit() }.take(2)
                    // Out-of-range input is flagged but not saved; the last valid value stands.
                    text.toIntOrNull()
                        ?.takeIf { it in MIN_CUSTOM_PHASE_MINUTES..MAX_CUSTOM_PHASE_MINUTES }
                        ?.let { viewModel.updateCustomPhaseTime(size, it) }
                },
                label = { Text(label) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                isError = !valid,
                supportingText = {
                    Text("$MIN_CUSTOM_PHASE_MINUTES-$MAX_CUSTOM_PHASE_MINUTES minutes")
                },
                trailingIcon = { Text("min", fontSize = 14.sp) },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

/**
 * Settings → Sizes: the fixed standard sizes (which can only be shown/hidden), then the user's custom sizes, which
 * can be added, renamed, recolored, reordered (= phase order) and removed while unused.
 */
@Composable
private fun SizesTabContent(viewModel: SessionViewModel) {
    var showDialog by remember { mutableStateOf(false) }
    var editingSize by remember { mutableStateOf<CustomSize?>(null) }
    var pendingDelete by remember { mutableStateOf<CustomSize?>(null) }
    var blockedDelete by remember { mutableStateOf<Pair<CustomSize, Int>?>(null) }
    val secondary = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)

    @Composable
    fun Swatch(argb: Long) {
        Box(modifier = Modifier.size(16.dp).background(Color(argb)))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text(
            text = "Standard sizes",
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 4.dp)
        )
        Text(
            "Hidden sizes are not offered in New Session.",
            fontSize = 13.sp,
            color = secondary,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        PhaseSize.entries.forEach { size ->
            val visible = size.id !in viewModel.hiddenStandardSizes
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Swatch(size.colorArgb)
                Text(
                    size.label,
                    fontSize = 16.sp,
                    color = if (visible) Color.Unspecified else secondary,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = visible,
                    onCheckedChange = { viewModel.setStandardSizeHidden(size, !it) }
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = "Custom sizes",
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 4.dp)
        )
        Text(
            "Custom sizes run after XL, in the order listed here.",
            fontSize = 13.sp,
            color = secondary,
            modifier = Modifier.padding(bottom = 8.dp)
        )

        val sizes = viewModel.customSizes
        sizes.forEachIndexed { index, size ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Swatch(size.color.argb)
                    Text(size.name, fontSize = 16.sp)
                }
                IconButton(
                    onClick = { viewModel.moveCustomSize(size.id, -1) },
                    enabled = index > 0
                ) {
                    Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Move up")
                }
                IconButton(
                    onClick = { viewModel.moveCustomSize(size.id, 1) },
                    enabled = index < sizes.lastIndex
                ) {
                    Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Move down")
                }
                TextButton(onClick = {
                    editingSize = size
                    showDialog = true
                }) {
                    Text("Edit")
                }
                TextButton(onClick = {
                    val uses = viewModel.sessionCountUsingSize(size.id)
                    if (uses > 0) blockedDelete = size to uses else pendingDelete = size
                }) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                editingSize = null
                showDialog = true
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Add size")
        }
    }

    if (showDialog) {
        SizeDialog(
            initial = editingSize,
            isNameTaken = { name -> viewModel.isSizeNameTaken(name, editingSize?.id) },
            onDismiss = { showDialog = false },
            onSave = { size ->
                if (editingSize == null) viewModel.addCustomSize(size)
                else viewModel.updateCustomSize(size)
                showDialog = false
            }
        )
    }

    pendingDelete?.let { size ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Remove size") },
            text = { Text("Remove \"${size.name}\"?") },
            confirmButton = {
                TextButton(onClick = {
                    // Re-checked here: a session may have been recorded since the dialog opened.
                    if (!viewModel.removeCustomSize(size.id)) {
                        blockedDelete = size to viewModel.sessionCountUsingSize(size.id)
                    }
                    pendingDelete = null
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            }
        )
    }

    blockedDelete?.let { (size, uses) ->
        AlertDialog(
            onDismissRequest = { blockedDelete = null },
            title = { Text("Size in use") },
            text = {
                Text(
                    if (uses > 0) {
                        "\"${size.name}\" is used in $uses session${if (uses == 1) "" else "s"}, so it " +
                            "can't be removed. Delete those sessions first, or keep the size."
                    } else {
                        "\"${size.name}\" is part of the running session, so it can't be removed now."
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = { blockedDelete = null }) { Text("OK") }
            }
        )
    }
}

@Composable
private fun SizeDialog(
    initial: CustomSize?,
    isNameTaken: (String) -> Boolean,
    onDismiss: () -> Unit,
    onSave: (CustomSize) -> Unit
) {
    var name by remember(initial) { mutableStateOf(initial?.name ?: "") }
    var color by remember(initial) { mutableStateOf(initial?.color ?: SizeColor.entries.first()) }
    val taken = name.isNotBlank() && isNameTaken(name)
    val canSave = name.isNotBlank() && !taken

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Add size" else "Edit size") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(MAX_SIZE_NAME_LENGTH) },
                    label = { Text("Name") },
                    singleLine = true,
                    isError = taken,
                    supportingText = if (taken) {
                        { Text("A size with this name already exists") }
                    } else null,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Color in statistics", fontSize = 13.sp)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SizeColor.entries.forEach { sizeColor ->
                        val isSelected = color == sizeColor
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .background(Color(sizeColor.argb))
                                .border(
                                    width = if (isSelected) 3.dp else 1.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.onSurface
                                            else MaterialTheme.colorScheme.outline
                                )
                                .clickable { color = sizeColor }
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (canSave) {
                        onSave(
                            if (initial == null) CustomSize(name = name.trim(), color = color)
                            else initial.copy(name = name.trim(), color = color)
                        )
                    }
                },
                enabled = canSave
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

/** Keeps a custom size's name short enough for chips, chart legends and the session heading. */
private const val MAX_SIZE_NAME_LENGTH = 20

@Composable
private fun TagsTabContent(viewModel: SessionViewModel) {
    var showDialog by remember { mutableStateOf(false) }
    var editingTag by remember { mutableStateOf<Tag?>(null) }
    var pendingDeleteTag by remember { mutableStateOf<Tag?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text(
            text = "Tags",
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 12.dp)
        )

        viewModel.tags.forEach { tag ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .background(tag.color.toComposeColor())
                    )
                    Text(tag.name, fontSize = 16.sp)
                }
                Row {
                    TextButton(onClick = {
                        editingTag = tag
                        showDialog = true
                    }) {
                        Text("Edit")
                    }
                    TextButton(onClick = { pendingDeleteTag = tag }) {
                        Text("Remove", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                editingTag = null
                showDialog = true
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Add tag")
        }
    }

    if (showDialog) {
        TagDialog(
            initial = editingTag,
            onDismiss = { showDialog = false },
            onSave = { tag ->
                if (editingTag == null) viewModel.addTag(tag)
                else viewModel.updateTag(tag)
                showDialog = false
            }
        )
    }

    if (pendingDeleteTag != null) {
        val errorColor = MaterialTheme.colorScheme.error
        AlertDialog(
            onDismissRequest = { pendingDeleteTag = null },
            title = { Text("Remove tag") },
            text = {
                Text(buildAnnotatedString {
                    append("Remove \"${pendingDeleteTag!!.name}\"?\n\n")
                    withStyle(SpanStyle(color = errorColor)) {
                        append("This tag will be removed from all sessions.")
                    }
                })
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removeTag(pendingDeleteTag!!)
                    pendingDeleteTag = null
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteTag = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun TagDialog(
    initial: Tag?,
    onDismiss: () -> Unit,
    onSave: (Tag) -> Unit
) {
    var name by remember(initial) { mutableStateOf(initial?.name ?: "") }
    var color by remember(initial) { mutableStateOf(initial?.color ?: TagColor.RED) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Add tag" else "Edit tag") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TagColor.entries.forEach { tagColor ->
                        val isSelected = color == tagColor
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .background(tagColor.toComposeColor())
                                .border(
                                    width = if (isSelected) 3.dp else 1.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.onSurface
                                            else MaterialTheme.colorScheme.outline
                                )
                                .clickable { color = tagColor }
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (name.isNotBlank()) {
                        onSave(
                            if (initial == null) Tag(name = name.trim(), color = color)
                            else initial.copy(name = name.trim(), color = color)
                        )
                    }
                },
                enabled = name.isNotBlank()
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

fun TagColor.toComposeColor(): Color = when (this) {
    TagColor.RED    -> Color(0xFFE53935)
    TagColor.ORANGE -> Color(0xFFFB8C00)
    TagColor.GREEN  -> Color(0xFF43A047)
    TagColor.BLUE   -> Color(0xFF1E88E5)
}

/** Date picker that sets Day 0; shared by Settings → Progress and the Home hint chip. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Day0PickerDialog(viewModel: SessionViewModel, onDismiss: () -> Unit) {
    val datePickerState = rememberDatePickerState(
        initialSelectedDateMillis = viewModel.day0Date
            ?.let { localMidnightToUtcMidnight(it) }
            ?: System.currentTimeMillis()
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                datePickerState.selectedDateMillis
                    ?.let { viewModel.updateDay0Date(utcMidnightToLocalMidnight(it)) }
                onDismiss()
            }) { Text("OK") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    ) {
        DatePicker(state = datePickerState)
    }
}

private fun utcMidnightToLocalMidnight(utcMillis: Long): Long {
    val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
    utc.timeInMillis = utcMillis
    return Calendar.getInstance().apply {
        set(utc.get(Calendar.YEAR), utc.get(Calendar.MONTH), utc.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}

private fun localMidnightToUtcMidnight(localMillis: Long): Long {
    val local = Calendar.getInstance()
    local.timeInMillis = localMillis
    return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}
