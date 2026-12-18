package com.pp.jiocall.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pp.jiocall.R
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.CallLogEntry
import com.pp.jiocall.data.ContactItem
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

@Composable
private fun ContactsEmptyState(
    isDark: Boolean,
    query: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(84.dp)
                .clip(CircleShape)
                .background(GooglePhoneColors.chipBg(isDark)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_person),
                contentDescription = null,
                tint = GooglePhoneColors.highlight(isDark),
                modifier = Modifier.size(38.dp),
            )
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = if (query.isBlank()) "No contacts yet" else "No matching contacts",
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = GooglePhoneColors.textPrimary(isDark),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (query.isBlank()) {
                "Contacts saved on this device show up here.\nGrant access or add one to get started."
            } else {
                "Try a different name or number"
            },
            fontSize = 13.5.sp,
            lineHeight = 19.sp,
            color = GooglePhoneColors.textSecondary(isDark),
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
fun ContactsScreen(
    contacts: List<ContactItem>,
    onImportContacts: () -> Unit,
    onDial: (String) -> Unit,
    onOpenDial: () -> Unit = {},
    accounts: List<Account> = emptyList(),
    statuses: Map<Long, AccountStatus> = emptyMap(),
    onOpenAccounts: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    isDark: Boolean = false,
    onToggleDarkMode: () -> Unit = {},
    calls: List<CallLogEntry> = emptyList(),
    hasActiveCall: Boolean = false,
    precomputedRows: List<ContactRowUi>? = null,
    sharedPlayback: RecordingPlaybackController? = null,
    onSyncContactsIfNeeded: () -> Unit = onImportContacts,
    onVideoCall: ((String) -> Unit)? = null,
    onDeleteCall: ((CallLogEntry) -> Unit)? = null,
    onHistoryVisibilityChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    var expandedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var historyKey by rememberSaveable { mutableStateOf<String?>(null) }
    var historyFallbackName by rememberSaveable { mutableStateOf("") }
    var historyFallbackNumber by rememberSaveable { mutableStateOf("") }
    fun clearHistory() {
        historyKey = null
        historyFallbackName = ""
        historyFallbackNumber = ""
    }
    // Back closes the open quick-action menu first, then clears search, then returns to Dial.
    BackHandler(enabled = historyKey == null && expandedKey != null) { expandedKey = null }
    LaunchedEffect(historyKey != null) {
        onHistoryVisibilityChanged(historyKey != null)
    }
    DisposableEffect(Unit) {
        onDispose { onHistoryVisibilityChanged(false) }
    }
    val playback = sharedPlayback ?: rememberRecordingPlaybackController(calls = calls, hasActiveCall = hasActiveCall)

    val regStatus = remember(accounts, statuses, isDark) {
        GooglePhoneColors.getRegistrationUiStatus(accounts, statuses, isDark)
    }

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_CONTACTS,
            ) == PackageManager.PERMISSION_GRANTED,
        )
    }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPermission = granted
        if (granted) {
            onImportContacts()
        }
    }

    LaunchedEffect(hasPermission) {
        if (hasPermission) {
            onSyncContactsIfNeeded()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_CONTACTS,
                ) == PackageManager.PERMISSION_GRANTED
                if (granted && !hasPermission) {
                    hasPermission = true
                    onImportContacts()
                } else {
                    hasPermission = granted
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var searchQuery by rememberSaveable { mutableStateOf("") }
    BackHandler(enabled = historyKey == null && expandedKey == null && searchQuery.isNotEmpty()) { searchQuery = "" }

    var fallbackRows by remember { mutableStateOf<List<ContactRowUi>>(emptyList()) }
    if (precomputedRows == null) {
        LaunchedEffect(contacts, calls) {
            fallbackRows = withContext(Dispatchers.Default) {
                UiIndexBuilder.buildContacts(contacts, calls)
            }
        }
    }
    val allRows = precomputedRows ?: fallbackRows

    val syncFiltered = remember(allRows, searchQuery) {
        if (allRows.size <= 400 || searchQuery.isBlank()) {
            filterContactRows(allRows, searchQuery)
        } else {
            null
        }
    }
    var asyncFiltered by remember { mutableStateOf(filterContactRows(allRows, searchQuery)) }
    LaunchedEffect(allRows, searchQuery) {
        if (syncFiltered == null) {
            asyncFiltered = withContext(Dispatchers.Default) {
                filterContactRows(allRows, searchQuery)
            }
        }
    }
    val filteredRows = syncFiltered ?: asyncFiltered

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
                placeholder = "Search contacts",
                voicePrompt = "Search contacts",
                isDark = isDark,
                regStatus = regStatus,
                onOpenAccounts = onOpenAccounts,
                onToggleDarkMode = onToggleDarkMode,
                onOpenSettings = onOpenSettings,
            )

            if (!hasPermission) {
                Spacer(Modifier.height(28.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = GooglePhoneColors.surfaceElevated(isDark)),
                    border = BorderStroke(1.dp, GooglePhoneColors.cardBorder(isDark)),
                    shape = RoundedCornerShape(24.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(GooglePhoneColors.chipBg(isDark)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_person),
                                contentDescription = null,
                                tint = GooglePhoneColors.highlight(isDark),
                                modifier = Modifier.size(34.dp),
                            )
                        }

                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = "Access device contacts",
                            style = MaterialTheme.typography.titleLarge,
                            color = GooglePhoneColors.textPrimary(isDark),
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Grant permission to search, view and call your phone contacts seamlessly through JioFiber.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = GooglePhoneColors.textSecondary(isDark),
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(20.dp))
                        Button(
                            onClick = { launcher.launch(Manifest.permission.READ_CONTACTS) },
                            colors = ButtonDefaults.buttonColors(containerColor = GooglePhoneColors.highlight(isDark)),
                            shape = RoundedCornerShape(20.dp),
                        ) {
                            Text("Allow access", color = if (isDark) Color(0xFF041E49) else Color.White, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            } else {
                Spacer(Modifier.height(12.dp))

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable {
                            runCatching {
                                val intent = Intent(Intent.ACTION_INSERT).apply {
                                    type = ContactsContract.Contacts.CONTENT_TYPE
                                }
                                context.startActivity(intent)
                            }
                        },
                    shape = RoundedCornerShape(16.dp),
                    color = GooglePhoneColors.chipBg(isDark),
                    border = BorderStroke(1.dp, GooglePhoneColors.cardBorder(isDark)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp, horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(GooglePhoneColors.highlight(isDark).copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Create new contact",
                                tint = GooglePhoneColors.highlight(isDark),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(14.dp))
                        Text(
                            text = "Create new contact",
                            color = GooglePhoneColors.highlight(isDark),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                if (filteredRows.isEmpty()) {
                    ContactsEmptyState(
                        isDark = isDark,
                        query = searchQuery,
                        modifier = Modifier.weight(1f),
                    )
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
                        items = filteredRows,
                        key = { it.key },
                        contentType = { "contact_row" },
                    ) { row ->
                        val contact = row.contact
                        val isExpanded = expandedKey == row.key
                        val cardColor by animateColorAsState(
                            targetValue = if (isExpanded) GooglePhoneColors.surface(isDark) else GooglePhoneColors.surfaceElevated(isDark),
                            animationSpec = tween(200, easing = FastOutSlowInEasing),
                            label = "contactCardBg",
                        )
                        val cardBorder by animateColorAsState(
                            targetValue = if (isExpanded) GooglePhoneColors.highlight(isDark).copy(alpha = 0.35f) else GooglePhoneColors.cardBorder(isDark),
                            animationSpec = tween(200, easing = FastOutSlowInEasing),
                            label = "contactCardBorder",
                        )

                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateItem(
                                    fadeInSpec = tween(180, easing = FastOutSlowInEasing),
                                    fadeOutSpec = tween(150),
                                    placementSpec = spring(dampingRatio = 0.86f, stiffness = 380f),
                                )
                                .clip(RoundedCornerShape(18.dp))
                                .clickable {
                                    expandedKey = if (isExpanded) null else row.key
                                },
                            shape = RoundedCornerShape(18.dp),
                            color = cardColor,
                            border = BorderStroke(1.dp, cardBorder),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 10.dp, horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier.width(30.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (row.isFirstOfGroup) {
                                            Text(
                                                text = row.initial,
                                                color = GooglePhoneColors.highlight(isDark),
                                                fontSize = 15.sp,
                                                fontWeight = FontWeight.Bold,
                                            )
                                        }
                                    }

                                    ContactAvatar(
                                        contact = contact,
                                        size = 42.dp,
                                    )

                                    Spacer(Modifier.width(14.dp))

                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = contact.name,
                                            fontSize = 15.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = GooglePhoneColors.textPrimary(isDark),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (row.formattedNumber.isNotBlank()) {
                                            Spacer(Modifier.height(2.dp))
                                            Text(
                                                text = row.formattedNumber,
                                                fontSize = 12.5.sp,
                                                color = GooglePhoneColors.textSecondary(isDark),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }

                                    if (contact.number.isNotBlank()) {
                                        Box(
                                            modifier = Modifier
                                                .size(38.dp)
                                                .clip(CircleShape)
                                                .background(GooglePhoneColors.chipBg(isDark))
                                                .clickable {
                                                    playback.stop()
                                                    expandedKey = null
                                                    onDial(contact.number)
                                                },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_call),
                                                contentDescription = "Call ${contact.name}",
                                                tint = GooglePhoneColors.CallGreen,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }

                                val latestRecPath = row.matchingHistory.firstOrNull { entry ->
                                    val p = entry.recordingPath
                                    p != null && p in playback.availableRecordings
                                }?.recordingPath
                                val isPlayingRec = latestRecPath != null && playback.playingPath == latestRecPath

                                ExpandableContactActions(
                                    visible = isExpanded,
                                    number = contact.number,
                                    isDark = isDark,
                                    recentCount = row.recentCount,
                                    whatsAppEnabled = row.whatsAppEnabled,
                                    recordingPath = latestRecPath,
                                    isRecordingPlaying = isPlayingRec,
                                    onToggleRecording = latestRecPath?.let { path -> { playback.toggle(path) } },
                                    onShareRecording = latestRecPath?.let { path ->
                                        { ContactActions.shareRecording(context, path) }
                                    },
                                    onShowAllRecents = {
                                        historyKey = row.key
                                        historyFallbackName = contact.name
                                        historyFallbackNumber = contact.number
                                    },
                                    onCall = {
                                        playback.stop()
                                        expandedKey = null
                                        onDial(contact.number)
                                    },
                                    onVideoCall = onVideoCall?.let { videoDial ->
                                        {
                                            playback.stop()
                                            expandedKey = null
                                            videoDial(contact.number)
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

        val contactsPlayingPath = playback.playingPath
        AnimatedVisibility(
            visible = contactsPlayingPath != null && historyKey == null,
            enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(tween(180)),
            exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut(tween(150)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 16.dp, end = 88.dp, bottom = 14.dp),
        ) {
            if (contactsPlayingPath != null) {
                InlineRecordingPlayerBar(
                    playingPath = contactsPlayingPath,
                    isDark = isDark,
                    playback = playback,
                    onShare = { ContactActions.shareRecording(context, contactsPlayingPath) },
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

        if (historyKey != null) {
            val liveRow = remember(historyKey, allRows, historyFallbackNumber) {
                allRows.firstOrNull { it.key == historyKey }
                    ?: allRows.firstOrNull {
                        historyFallbackNumber.isNotBlank() &&
                            it.contact.number.trim() == historyFallbackNumber.trim()
                    }
            }
            val liveName = liveRow?.contact?.name ?: historyFallbackName
            val liveNumber = liveRow?.contact?.number ?: historyFallbackNumber
            val liveHistory = remember(liveRow, calls, liveNumber) {
                liveRow?.matchingHistory
                    ?: com.pp.jiocall.ui.components.ContactActions.matchingHistory(calls, liveNumber)
            }
            CallHistoryScreen(
                title = liveName,
                number = liveNumber,
                history = liveHistory,
                isDark = isDark,
                playback = playback,
                onCall = {
                    playback.stop()
                    clearHistory()
                    expandedKey = null
                    onDial(liveNumber)
                },
                onDismiss = { clearHistory() },
                photoUri = liveRow?.contact?.photoUri,
                onVideoCall = onVideoCall?.let { videoDial ->
                    {
                        playback.stop()
                        clearHistory()
                        expandedKey = null
                        videoDial(liveNumber)
                    }
                },
                onDeleteEntry = onDeleteCall?.let { delete ->
                    { item -> delete(item) }
                },
            )
        }
    }
}

internal fun filterContactRows(
    allRows: List<ContactRowUi>,
    searchQuery: String,
): List<ContactRowUi> {
    val q = searchQuery.trim().lowercase()
    if (q.isEmpty()) return allRows
    val matching = allRows.filter { it.searchKeyLower.contains(q) || it.contact.matches(q) }
    var lastInit = ""
    return matching.map { row ->
        val first = row.initial != lastInit
        lastInit = row.initial
        if (row.isFirstOfGroup == first) row else row.copy(isFirstOfGroup = first)
    }
}
