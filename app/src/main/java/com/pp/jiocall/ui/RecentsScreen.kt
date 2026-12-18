package com.pp.jiocall.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pp.jiocall.R
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.CallLogEntry
import com.pp.jiocall.data.GooglePhoneColors
import com.pp.jiocall.sip.AccountStatus
import com.pp.jiocall.ui.components.ContactActions
import com.pp.jiocall.ui.components.ContactAvatar
import com.pp.jiocall.ui.components.ExpandableContactActions
import com.pp.jiocall.ui.components.InlineRecordingPlayerBar
import com.pp.jiocall.ui.components.RecordingPlaybackController
import com.pp.jiocall.ui.components.rememberRecordingPlaybackController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class GroupedCallLog(
    val entry: CallLogEntry,
    val count: Int,
    val history: List<CallLogEntry>,
)

internal enum class RecentsFilter(val label: String) {
    ALL("All"),
    MISSED("Missed"),
    RECORDED("Recorded"),
}

@Composable
fun RecentsScreen(
    calls: List<CallLogEntry>,
    onDial: (CallLogEntry) -> Unit,
    onClear: () -> Unit,
    resolveName: ((String) -> String?)? = null,
    onOpenDial: () -> Unit = {},
    accounts: List<Account> = emptyList(),
    statuses: Map<Long, AccountStatus> = emptyMap(),
    onOpenAccounts: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    isDark: Boolean = false,
    onToggleDarkMode: () -> Unit = {},
    resolvePhotoUri: ((String) -> String?)? = null,
    hasActiveCall: Boolean = false,
    precomputedItems: List<RecentsItemUi>? = null,
    sharedPlayback: RecordingPlaybackController? = null,
    onVideoCall: ((CallLogEntry) -> Unit)? = null,
    onDeleteCall: ((CallLogEntry) -> Unit)? = null,
    onHistoryVisibilityChanged: (Boolean) -> Unit = {},
    dismissHistorySignal: Int = 0,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var filterName by rememberSaveable { mutableStateOf(RecentsFilter.ALL.name) }
    val activeFilter = remember(filterName) {
        runCatching { RecentsFilter.valueOf(filterName) }.getOrDefault(RecentsFilter.ALL)
    }
    var expandedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var showClearDialog by remember { mutableStateOf(false) }
    var historyKey by rememberSaveable { mutableStateOf<String?>(null) }
    var historyFallbackTitle by rememberSaveable { mutableStateOf("") }
    var historyFallbackNumber by rememberSaveable { mutableStateOf("") }
    var historyFallbackAccount by rememberSaveable { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<CallLogEntry?>(null) }
    fun clearHistory() {
        historyKey = null
        historyFallbackTitle = ""
        historyFallbackNumber = ""
        historyFallbackAccount = ""
    }
    // Back closes the open quick-action menu first, then clears search, then returns to Dial.
    BackHandler(enabled = historyKey == null && expandedKey != null) { expandedKey = null }
    BackHandler(enabled = historyKey == null && expandedKey == null && searchQuery.isNotEmpty()) { searchQuery = "" }
    LaunchedEffect(historyKey != null) {
        onHistoryVisibilityChanged(historyKey != null)
    }
    LaunchedEffect(dismissHistorySignal) {
        if (dismissHistorySignal > 0) clearHistory()
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { onHistoryVisibilityChanged(false) }
    }

    val context = LocalContext.current
    val playback = sharedPlayback ?: rememberRecordingPlaybackController(calls = calls, hasActiveCall = hasActiveCall)

    val regStatus = remember(accounts, statuses, isDark) {
        GooglePhoneColors.getRegistrationUiStatus(accounts, statuses, isDark)
    }

    // Fallback path keeps standalone previews/tests working off Main thread
    var fallbackItems by remember { mutableStateOf<List<RecentsItemUi>>(emptyList()) }
    if (precomputedItems == null) {
        LaunchedEffect(calls, playback.availableRecordings) {
            fallbackItems = withContext(Dispatchers.Default) {
                val emptyIndex = ContactLookupIndex(emptyList())
                UiIndexBuilder.buildRecents(calls, emptyIndex, playback.availableRecordings)
            }
        }
    }
    val sourceItems = precomputedItems ?: fallbackItems

    val missedCount = remember(sourceItems) { sourceItems.count { it.hasMissed } }
    val recordedCount = remember(sourceItems) { sourceItems.count { it.hasRecording } }

    val syncFiltered = remember(sourceItems, searchQuery, activeFilter) {
        if (sourceItems.size <= 400 || (searchQuery.isBlank() && activeFilter == RecentsFilter.ALL)) {
            filterRecentsItems(sourceItems, searchQuery, activeFilter)
        } else {
            null
        }
    }
    var asyncFiltered by remember { mutableStateOf(filterRecentsItems(sourceItems, searchQuery, activeFilter)) }
    LaunchedEffect(sourceItems, searchQuery, activeFilter) {
        if (syncFiltered == null) {
            asyncFiltered = withContext(Dispatchers.Default) {
                filterRecentsItems(sourceItems, searchQuery, activeFilter)
            }
        }
    }
    val displayedItems = syncFiltered ?: asyncFiltered

    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(GooglePhoneColors.background(isDark)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
                .focusProperties { canFocus = historyKey == null },
        ) {
            Spacer(Modifier.height(12.dp))

            GooglePhoneSearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "Search recent calls",
                voicePrompt = "Search recent calls",
                isDark = isDark,
                regStatus = regStatus,
                onOpenAccounts = onOpenAccounts,
                onToggleDarkMode = onToggleDarkMode,
                onOpenSettings = onOpenSettings,
                extraMenuItems = { dismissMenu ->
                    DropdownMenuItem(
                        text = { Text("Clear call history", color = GooglePhoneColors.textPrimary(isDark)) },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = null,
                                tint = GooglePhoneColors.textSecondary(isDark),
                            )
                        },
                        enabled = calls.isNotEmpty(),
                        onClick = {
                            dismissMenu()
                            showClearDialog = true
                        },
                    )
                },
            )

            Spacer(Modifier.height(10.dp))

            // Quick Filter Chips Row (All / Missed / Recorded)
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RecentsFilter.entries.forEach { filter ->
                    val count = when (filter) {
                        RecentsFilter.ALL -> sourceItems.size
                        RecentsFilter.MISSED -> missedCount
                        RecentsFilter.RECORDED -> recordedCount
                    }
                    val selected = activeFilter == filter
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (selected) GooglePhoneColors.chipSelectedBg(isDark) else GooglePhoneColors.chipBg(isDark),
                        border = BorderStroke(
                            1.dp,
                            if (selected) GooglePhoneColors.highlight(isDark).copy(alpha = 0.45f) else GooglePhoneColors.cardBorder(isDark),
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { filterName = filter.name },
                    ) {
                        Text(
                            text = if (count > 0 && filter != RecentsFilter.ALL) "${filter.label} ($count)" else filter.label,
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) GooglePhoneColors.highlight(isDark) else GooglePhoneColors.textSecondary(isDark),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            if (displayedItems.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(CircleShape)
                                .background(GooglePhoneColors.surface(isDark)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_call),
                                contentDescription = null,
                                tint = GooglePhoneColors.textSecondary(isDark),
                                modifier = Modifier.size(34.dp),
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = when {
                                searchQuery.isNotEmpty() -> "No matching calls"
                                activeFilter == RecentsFilter.MISSED -> "No missed calls"
                                activeFilter == RecentsFilter.RECORDED -> "No recorded calls"
                                else -> "No recent calls"
                            },
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = GooglePhoneColors.textPrimary(isDark),
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = if (searchQuery.isNotEmpty()) {
                                "Try a different name or number"
                            } else {
                                "Calls you make and receive will appear here"
                            },
                            fontSize = 14.sp,
                            color = GooglePhoneColors.textSecondary(isDark),
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        bottom = if (playback.playingPath != null && historyKey == null) 144.dp else 88.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(
                        items = displayedItems,
                        key = { it.key },
                        contentType = { "recent_row" },
                    ) { item ->
                        val entry = item.entry
                        val isExpanded = expandedKey == item.key
                        val displayName = item.displayName
                        val isMissed = item.latestMissed
                        val missedTextColor = if (isDark) Color(0xFFF28B82) else Color(0xFFD93025)
                        val recPath = item.recordingPath?.takeIf { item.hasRecording }
                        val isPlaying = recPath != null && playback.playingPath == recPath
                        val dirIconRes = when {
                            isMissed -> R.drawable.ic_call_missed
                            entry.outgoing -> R.drawable.ic_call_made
                            else -> R.drawable.ic_call_received
                        }
                        val dirColor = when {
                            isMissed -> missedTextColor
                            entry.outgoing -> GooglePhoneColors.highlight(isDark)
                            else -> GooglePhoneColors.CallGreen
                        }
                        val dirLabel = when {
                            isMissed -> "Missed"
                            entry.outgoing -> "Outgoing"
                            else -> "Incoming"
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateItem(
                                    fadeInSpec = tween(180, easing = FastOutSlowInEasing),
                                    fadeOutSpec = tween(150),
                                    placementSpec = spring(dampingRatio = 0.86f, stiffness = 380f),
                                ),
                        ) {
                            if (item.isFirstInBucket && searchQuery.isEmpty() && activeFilter == RecentsFilter.ALL) {
                                Text(
                                    text = item.dateBucket,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = GooglePhoneColors.highlight(isDark),
                                    modifier = Modifier.padding(start = 6.dp, top = 8.dp, bottom = 4.dp),
                                )
                            }

                            val cardBg by animateColorAsState(
                                targetValue = if (isExpanded) GooglePhoneColors.surface(isDark) else GooglePhoneColors.surfaceElevated(isDark),
                                animationSpec = tween(200, easing = FastOutSlowInEasing),
                                label = "recentCardBg",
                            )
                            val cardBorder by animateColorAsState(
                                targetValue = if (isExpanded) GooglePhoneColors.highlight(isDark).copy(alpha = 0.35f) else GooglePhoneColors.cardBorder(isDark),
                                animationSpec = tween(200, easing = FastOutSlowInEasing),
                                label = "recentCardBorder",
                            )

                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(18.dp))
                                    .clickable {
                                        expandedKey = if (isExpanded) null else item.key
                                    },
                                shape = RoundedCornerShape(18.dp),
                                color = cardBg,
                                border = BorderStroke(1.dp, cardBorder),
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        ContactAvatar(
                                            name = displayName,
                                            photoUri = item.photoUri,
                                            size = 44.dp,
                                        )

                                        Spacer(Modifier.width(12.dp))

                                        Column(modifier = Modifier.weight(1f)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    text = displayName,
                                                    fontSize = 15.5.sp,
                                                    fontWeight = if (isMissed) FontWeight.SemiBold else FontWeight.Medium,
                                                    color = if (isMissed) missedTextColor else GooglePhoneColors.textPrimary(isDark),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false),
                                                )
                                                if (item.count > 1) {
                                                    Spacer(Modifier.width(5.dp))
                                                    Text(
                                                        text = "(${item.count})",
                                                        fontSize = 13.5.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        color = if (isMissed) missedTextColor.copy(alpha = 0.9f) else GooglePhoneColors.textSecondary(isDark),
                                                    )
                                                }
                                            }
                                            Spacer(Modifier.height(3.dp))
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Icon(
                                                    painter = painterResource(dirIconRes),
                                                    contentDescription = dirLabel,
                                                    tint = dirColor,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                                Spacer(Modifier.width(5.dp))
                                                Text(
                                                    text = buildString {
                                                        append(dirLabel)
                                                        append(" • ")
                                                        append(item.timeText)
                                                        if (item.durationText.isNotEmpty()) {
                                                            append(" • ")
                                                            append(item.durationText)
                                                        }
                                                    },
                                                    fontSize = 12.5.sp,
                                                    color = GooglePhoneColors.textSecondary(isDark),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            if (entry.accountTitle.isNotEmpty() || item.hasRecording) {
                                                Spacer(Modifier.height(5.dp))
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    if (entry.accountTitle.isNotEmpty()) {
                                                        Surface(
                                                            shape = RoundedCornerShape(8.dp),
                                                            color = GooglePhoneColors.chipBg(isDark),
                                                        ) {
                                                            Text(
                                                                text = entry.accountTitle,
                                                                fontSize = 10.5.sp,
                                                                fontWeight = FontWeight.Medium,
                                                                color = GooglePhoneColors.textSecondary(isDark),
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                                            )
                                                        }
                                                    }
                                                    if (recPath != null) {
                                                        Surface(
                                                            shape = RoundedCornerShape(8.dp),
                                                            color = if (isPlaying) {
                                                                Color(0xFFD32F2F).copy(alpha = 0.14f)
                                                            } else {
                                                                GooglePhoneColors.highlight(isDark).copy(alpha = 0.14f)
                                                            },
                                                            modifier = Modifier
                                                                .clip(RoundedCornerShape(8.dp))
                                                                .clickable { playback.toggle(recPath) },
                                                        ) {
                                                            Row(
                                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                                                verticalAlignment = Alignment.CenterVertically,
                                                            ) {
                                                                Icon(
                                                                    painter = painterResource(
                                                                        if (isPlaying) R.drawable.ic_pause else R.drawable.ic_graphic_eq,
                                                                    ),
                                                                    contentDescription = null,
                                                                    tint = if (isPlaying) Color(0xFFD32F2F) else GooglePhoneColors.highlight(isDark),
                                                                    modifier = Modifier.size(12.dp),
                                                                )
                                                                Spacer(Modifier.width(4.dp))
                                                                Text(
                                                                    text = when {
                                                                        isPlaying -> "Playing"
                                                                        item.recordedCount > 1 -> "Recorded (${item.recordedCount})"
                                                                        else -> "Recorded"
                                                                    },
                                                                    fontSize = 10.5.sp,
                                                                    fontWeight = FontWeight.SemiBold,
                                                                    color = if (isPlaying) Color(0xFFD32F2F) else GooglePhoneColors.highlight(isDark),
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }

                                        if (recPath != null) {
                                            Spacer(Modifier.width(4.dp))
                                            Box(
                                                modifier = Modifier
                                                    .size(36.dp)
                                                    .clip(CircleShape)
                                                    .background(
                                                        if (isPlaying) Color(0xFFD32F2F).copy(alpha = 0.14f)
                                                        else GooglePhoneColors.highlight(isDark).copy(alpha = 0.12f),
                                                    )
                                                    .clickable { playback.toggle(recPath) },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    painter = painterResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow),
                                                    contentDescription = if (isPlaying) "Stop Recording" else "Play Recording",
                                                    tint = if (isPlaying) Color(0xFFD32F2F) else GooglePhoneColors.highlight(isDark),
                                                    modifier = Modifier.size(19.dp),
                                                )
                                            }
                                        }

                                        Spacer(Modifier.width(6.dp))

                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(CircleShape)
                                                .background(GooglePhoneColors.CallGreen.copy(alpha = 0.14f))
                                                .clickable {
                                                    playback.stop()
                                                    expandedKey = null
                                                    onDial(entry)
                                                },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_call),
                                                contentDescription = "Call $displayName",
                                                tint = GooglePhoneColors.CallGreen,
                                                modifier = Modifier.size(19.dp),
                                            )
                                        }
                                    }

                                    ExpandableContactActions(
                                        visible = isExpanded,
                                        number = entry.number,
                                        isDark = isDark,
                                        recentCount = item.matchingCount,
                                        subtitle = if (item.showNumberSubtitle) item.formattedNumber else null,
                                        whatsAppEnabled = item.whatsAppEnabled,
                                        recordingPath = recPath,
                                        isRecordingPlaying = isPlaying,
                                        onToggleRecording = recPath?.let { path -> { playback.toggle(path) } },
                                        onShareRecording = recPath?.let { path ->
                                            { ContactActions.shareRecording(context, path) }
                                        },
                                        onShowAllRecents = {
                                            historyKey = item.key
                                            historyFallbackTitle = displayName
                                            historyFallbackNumber = entry.number
                                            historyFallbackAccount = entry.accountTitle
                                        },
                                        onCall = {
                                            playback.stop()
                                            expandedKey = null
                                            onDial(entry)
                                        },
                                        onVideoCall = onVideoCall?.let { videoDial ->
                                            {
                                                playback.stop()
                                                expandedKey = null
                                                videoDial(entry)
                                            }
                                        },
                                        onDelete = onDeleteCall?.let { delete ->
                                            {
                                                playback.stop()
                                                expandedKey = null
                                                pendingDelete = entry
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val activePlayingPath = playback.playingPath
        AnimatedVisibility(
            visible = activePlayingPath != null && historyKey == null,
            enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(tween(180)),
            exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut(tween(150)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 16.dp, end = 88.dp, bottom = 14.dp),
        ) {
            if (activePlayingPath != null) {
                InlineRecordingPlayerBar(
                    playingPath = activePlayingPath,
                    isDark = isDark,
                    playback = playback,
                    onShare = { ContactActions.shareRecording(context, activePlayingPath) },
                )
            }
        }

        FloatingActionButton(
            onClick = onOpenDial,
            containerColor = GooglePhoneColors.fabContainer(isDark),
            contentColor = GooglePhoneColors.fabContent(isDark),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 20.dp, bottom = 22.dp)
                .size(56.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_dialpad),
                contentDescription = "Open Dialpad",
                modifier = Modifier.size(24.dp),
            )
        }

        if (showClearDialog) {
            AlertDialog(
                onDismissRequest = { showClearDialog = false },
                title = { Text("Clear call history?") },
                text = { Text("This will also remove saved call recordings from this device.") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showClearDialog = false
                            playback.stop()
                            expandedKey = null
                            onClear()
                        },
                    ) { Text("Clear", color = Color(0xFFD32F2F)) }
                },
                dismissButton = {
                    TextButton(onClick = { showClearDialog = false }) { Text("Cancel") }
                },
            )
        }

        if (historyKey != null) {
            val liveItem = remember(historyKey, sourceItems, historyFallbackNumber) {
                sourceItems.firstOrNull { it.key == historyKey }
                    ?: sourceItems.firstOrNull {
                        historyFallbackNumber.isNotBlank() &&
                            (it.entry.number.trim() == historyFallbackNumber.trim() ||
                                com.pp.jiocall.data.PhoneUtils.matches(it.entry.number, historyFallbackNumber))
                    }
            }
            val liveTitle = liveItem?.displayName ?: historyFallbackTitle
            val liveNumber = liveItem?.entry?.number ?: historyFallbackNumber
            val liveHistory = remember(liveItem, calls, liveNumber) {
                liveItem?.matchingHistory
                    ?: com.pp.jiocall.ui.components.ContactActions.matchingHistory(calls, liveNumber)
            }
            val dialEntry = liveItem?.entry ?: CallLogEntry(
                number = liveNumber,
                name = liveTitle,
                accountTitle = historyFallbackAccount,
            )
            CallHistoryScreen(
                title = liveTitle,
                number = liveNumber,
                history = liveHistory,
                isDark = isDark,
                playback = playback,
                onCall = {
                    playback.stop()
                    clearHistory()
                    expandedKey = null
                    onDial(dialEntry)
                },
                onDismiss = { clearHistory() },
                photoUri = liveItem?.photoUri,
                onVideoCall = onVideoCall?.let { videoDial ->
                    {
                        playback.stop()
                        clearHistory()
                        expandedKey = null
                        videoDial(dialEntry)
                    }
                },
                onDeleteEntry = onDeleteCall?.let { delete ->
                    { item -> delete(item) }
                },
            )
        }

        pendingDelete?.let { entry ->
            AlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = { Text("Delete this call?") },
                text = { Text("This call and its recording will be removed from the call log.") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingDelete = null
                            onDeleteCall?.invoke(entry)
                        },
                    ) { Text("Delete", color = Color(0xFFD32F2F)) }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
                },
            )
        }
    }
}

internal fun filterRecentsItems(
    sourceItems: List<RecentsItemUi>,
    searchQuery: String,
    filter: RecentsFilter,
): List<RecentsItemUi> {
    val q = searchQuery.trim().lowercase()
    val byFilter = when (filter) {
        RecentsFilter.ALL -> sourceItems
        RecentsFilter.MISSED -> sourceItems.filter { it.hasMissed }
        RecentsFilter.RECORDED -> sourceItems.filter { it.hasRecording }
    }
    return if (q.isEmpty()) byFilter else byFilter.filter { it.searchKeyLower.contains(q) }
}
