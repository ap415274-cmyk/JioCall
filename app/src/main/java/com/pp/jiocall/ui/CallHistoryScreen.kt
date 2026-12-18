package com.pp.jiocall.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pp.jiocall.R
import com.pp.jiocall.data.CallLogEntry
import com.pp.jiocall.data.GooglePhoneColors
import com.pp.jiocall.data.PhoneUtils
import com.pp.jiocall.sip.CallRecorder
import com.pp.jiocall.ui.components.ContactActions
import com.pp.jiocall.ui.components.ContactAvatar
import com.pp.jiocall.ui.components.InlineRecordingPlayerBar
import com.pp.jiocall.ui.components.RecordingPlaybackController
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val historyTimeFmt = ThreadLocal.withInitial { SimpleDateFormat("h:mm a", Locale.getDefault()) }
private val historyDayFmt = ThreadLocal.withInitial { SimpleDateFormat("d MMM yyyy", Locale.getDefault()) }

private fun historyDayLabel(startedAt: Long, now: Long = System.currentTimeMillis()): String {
    val calNow = Calendar.getInstance().apply { timeInMillis = now }
    val todayStart = startOfDay(calNow)
    val yesterdayStart = todayStart - 86_400_000L
    return when {
        startedAt >= todayStart -> "Today"
        startedAt >= yesterdayStart -> "Yesterday"
        else -> historyDayFmt.get()!!.format(Date(startedAt))
    }
}

private fun startOfDay(cal: Calendar): Long {
    val copy = Calendar.getInstance().apply {
        timeInMillis = cal.timeInMillis
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    return copy.timeInMillis
}

private fun fullTimestamp(startedAt: Long, now: Long = System.currentTimeMillis()): String {
    val day = historyDayLabel(startedAt, now)
    val time = historyTimeFmt.get()!!.format(Date(startedAt))
    return "$day, $time"
}

private enum class HistoryFilter(val label: String) {
    ALL("All calls"),
    MISSED("Missed"),
    RECORDED("Recorded"),
}

/**
 * Full-screen call history manager for one contact or number.
 * Shows summary stats, date-grouped calls with exact timestamps, recording playback with seek,
 * and per-call delete with confirmation.
 */
@Composable
fun CallHistoryScreen(
    title: String,
    number: String,
    history: List<CallLogEntry>,
    isDark: Boolean,
    playback: RecordingPlaybackController,
    onCall: () -> Unit,
    onDismiss: () -> Unit,
    photoUri: String? = null,
    onVideoCall: (() -> Unit)? = null,
    onDeleteEntry: ((CallLogEntry) -> Unit)? = null,
) {
    val context = LocalContext.current
    val formattedNumber = remember(number) {
        PhoneUtils.formatForDisplay(number).ifBlank { number }
    }
    var filterName by remember { mutableStateOf(HistoryFilter.ALL.name) }
    val filter = remember(filterName) {
        runCatching { HistoryFilter.valueOf(filterName) }.getOrDefault(HistoryFilter.ALL)
    }
    var pendingDelete by remember { mutableStateOf<CallLogEntry?>(null) }

    BackHandler(enabled = pendingDelete == null) { onDismiss() }

    val missedCount = remember(history) { history.count { it.missed } }
    val recordedCount = remember(history, playback.availableRecordings) {
        history.count { it.recordingPath != null && it.recordingPath in playback.availableRecordings }
    }
    val totalTalkSeconds = remember(history) { history.sumOf { it.durationSeconds } }
    val visible = remember(history, filter, playback.availableRecordings) {
        when (filter) {
            HistoryFilter.ALL -> history
            HistoryFilter.MISSED -> history.filter { it.missed }
            HistoryFilter.RECORDED -> history.filter {
                it.recordingPath != null && it.recordingPath in playback.availableRecordings
            }
        }
    }
    val now = remember(history) { System.currentTimeMillis() }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                indication = null,
            ) {},
        color = GooglePhoneColors.background(isDark),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // ---- Header bar ----
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 8.dp, top = 10.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp)) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = GooglePhoneColors.textPrimary(isDark),
                    )
                }
                Spacer(Modifier.width(4.dp))
                ContactAvatar(
                    name = title.ifBlank { formattedNumber.ifBlank { "Unknown" } },
                    photoUri = photoUri,
                    size = 38.dp,
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title.ifBlank { formattedNumber.ifBlank { "Unknown" } },
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = GooglePhoneColors.textPrimary(isDark),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (formattedNumber.isNotBlank() && title != formattedNumber) {
                        Text(
                            text = formattedNumber,
                            fontSize = 12.5.sp,
                            color = GooglePhoneColors.textSecondary(isDark),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (number.isNotBlank()) {
                    HeaderAction(
                        iconRes = R.drawable.ic_copy,
                        description = "Copy number",
                        tint = GooglePhoneColors.textSecondary(isDark),
                        onClick = { ContactActions.copyNumber(context, number) },
                    )
                    HeaderAction(
                        iconRes = R.drawable.ic_message,
                        description = "Message",
                        tint = GooglePhoneColors.highlight(isDark),
                        onClick = { ContactActions.openSms(context, number) },
                    )
                    if (onVideoCall != null) {
                        HeaderAction(
                            iconRes = R.drawable.ic_videocam,
                            description = "Video call",
                            tint = GooglePhoneColors.highlight(isDark),
                            onClick = onVideoCall,
                        )
                    }
                    HeaderAction(
                        iconRes = R.drawable.ic_call,
                        description = "Call",
                        tint = GooglePhoneColors.CallGreen,
                        onClick = onCall,
                    )
                }
            }

            // ---- Summary card ----
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                shape = RoundedCornerShape(18.dp),
                color = GooglePhoneColors.surface(isDark),
                border = BorderStroke(1.dp, GooglePhoneColors.cardBorder(isDark)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 14.dp, horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    SummaryStat(
                        value = history.size.toString(),
                        label = "Total calls",
                        isDark = isDark,
                    )
                    SummaryStat(
                        value = missedCount.toString(),
                        label = "Missed",
                        isDark = isDark,
                        valueColor = if (missedCount > 0) Color(0xFFE53935) else null,
                    )
                    SummaryStat(
                        value = formatDuration(totalTalkSeconds),
                        label = "Talk time",
                        isDark = isDark,
                    )
                    if (recordedCount > 0) {
                        SummaryStat(
                            value = recordedCount.toString(),
                            label = "Recorded",
                            isDark = isDark,
                            valueColor = GooglePhoneColors.highlight(isDark),
                        )
                    }
                }
            }

            // ---- Filter chips ----
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HistoryFilter.entries.forEach { option ->
                    val selected = filter == option
                    val count = when (option) {
                        HistoryFilter.ALL -> history.size
                        HistoryFilter.MISSED -> missedCount
                        HistoryFilter.RECORDED -> recordedCount
                    }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (selected) GooglePhoneColors.chipSelectedBg(isDark) else GooglePhoneColors.chipBg(isDark),
                        border = BorderStroke(
                            1.dp,
                            if (selected) GooglePhoneColors.highlight(isDark).copy(alpha = 0.45f) else GooglePhoneColors.cardBorder(isDark),
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { filterName = option.name },
                    ) {
                        Text(
                            text = "${option.label} ($count)",
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) GooglePhoneColors.highlight(isDark) else GooglePhoneColors.textSecondary(isDark),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            if (visible.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = when (filter) {
                                HistoryFilter.MISSED -> "No missed calls"
                                HistoryFilter.RECORDED -> "No recorded calls"
                                HistoryFilter.ALL -> "No calls yet"
                            },
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = GooglePhoneColors.textPrimary(isDark),
                        )
                    }
                }
            } else {
                val activeHere = playback.playingPath?.takeIf { path ->
                    visible.any { it.recordingPath == path }
                }
                if (activeHere != null) {
                    InlineRecordingPlayerBar(
                        playingPath = activeHere,
                        isDark = isDark,
                        playback = playback,
                        onShare = { ContactActions.shareRecording(context, activeHere) },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }

                // Date-grouped list
                val grouped = remember(visible, now) {
                    val map = LinkedHashMap<String, MutableList<CallLogEntry>>()
                    for (item in visible.sortedByDescending { it.startedAt }) {
                        val key = historyDayLabel(item.startedAt, now)
                        map.getOrPut(key) { ArrayList() }.add(item)
                    }
                    map.toList()
                }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    grouped.forEach { (dayLabel, entries) ->
                        item(key = "header_$dayLabel") {
                            Text(
                                text = dayLabel,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = GooglePhoneColors.highlight(isDark),
                                modifier = Modifier.padding(start = 4.dp, top = 10.dp, bottom = 2.dp),
                            )
                        }
                        items(entries, key = { "${it.id}_${it.startedAt}" }) { item ->
                            HistoryRow(
                                item = item,
                                isDark = isDark,
                                playback = playback,
                                canDelete = onDeleteEntry != null,
                                onDelete = { pendingDelete = item },
                            )
                        }
                    }
                }
            }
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
                            if (entry.recordingPath != null && playback.playingPath == entry.recordingPath) {
                                playback.stop()
                            }
                            onDeleteEntry?.invoke(entry)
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

@Composable
private fun HeaderAction(
    iconRes: Int,
    description: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .padding(start = 2.dp)
            .size(36.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = description,
            tint = tint,
            modifier = Modifier.size(19.dp),
        )
    }
}

@Composable
private fun SummaryStat(
    value: String,
    label: String,
    isDark: Boolean,
    valueColor: Color? = null,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = valueColor ?: GooglePhoneColors.textPrimary(isDark),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            fontSize = 11.5.sp,
            color = GooglePhoneColors.textSecondary(isDark),
        )
    }
}

@Composable
private fun HistoryRow(
    item: CallLogEntry,
    isDark: Boolean,
    playback: RecordingPlaybackController,
    canDelete: Boolean,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val dirIconRes = when {
        item.missed -> R.drawable.ic_call_missed
        item.outgoing -> R.drawable.ic_call_made
        else -> R.drawable.ic_call_received
    }
    val glyphColor = when {
        item.missed -> if (isDark) Color(0xFFF28B82) else Color(0xFFD93025)
        item.outgoing -> GooglePhoneColors.highlight(isDark)
        else -> GooglePhoneColors.CallGreen
    }
    val typeLabel = when {
        item.missed -> "Missed call"
        item.outgoing -> "Outgoing call"
        else -> "Incoming call"
    }
    val recPath = item.recordingPath?.takeIf { it in playback.availableRecordings }
    val isPlaying = recPath != null && playback.playingPath == recPath

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp),
        color = GooglePhoneColors.surfaceElevated(isDark),
        border = BorderStroke(
            1.dp,
            if (isPlaying) GooglePhoneColors.highlight(isDark).copy(alpha = 0.45f) else GooglePhoneColors.cardBorder(isDark),
        ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(glyphColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(dirIconRes),
                        contentDescription = typeLabel,
                        tint = glyphColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = buildString {
                            append(typeLabel)
                            if (item.durationSeconds > 0) {
                                append(" · ")
                                append(item.formattedDuration())
                            }
                        },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (item.missed) glyphColor else GooglePhoneColors.textPrimary(isDark),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = buildString {
                            append(fullTimestamp(item.startedAt))
                            if (item.accountTitle.isNotEmpty()) {
                                append(" · ")
                                append(item.accountTitle)
                            }
                        },
                        fontSize = 12.sp,
                        color = GooglePhoneColors.textSecondary(isDark),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (canDelete) {
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete),
                            contentDescription = "Delete call",
                            tint = GooglePhoneColors.textSecondary(isDark),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            if (recPath != null) {
                val recTitle = remember(recPath) { CallRecorder.recordingDisplayName(context, recPath) }
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { playback.toggle(recPath) },
                    shape = RoundedCornerShape(12.dp),
                    color = GooglePhoneColors.chipBg(isDark),
                    border = BorderStroke(
                        1.dp,
                        if (isPlaying) GooglePhoneColors.highlight(isDark).copy(alpha = 0.5f) else GooglePhoneColors.cardBorder(isDark),
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isPlaying) Color(0xFFD32F2F).copy(alpha = 0.16f)
                                    else GooglePhoneColors.highlight(isDark).copy(alpha = 0.16f),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow),
                                contentDescription = if (isPlaying) "Stop recording" else "Play recording",
                                tint = if (isPlaying) Color(0xFFD32F2F) else GooglePhoneColors.highlight(isDark),
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        Spacer(Modifier.width(9.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_graphic_eq),
                                    contentDescription = null,
                                    tint = if (isPlaying) Color(0xFFD32F2F) else GooglePhoneColors.highlight(isDark),
                                    modifier = Modifier.size(13.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = if (isPlaying) "Playing recording" else "Call recording",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isPlaying) Color(0xFFD32F2F) else GooglePhoneColors.highlight(isDark),
                                )
                            }
                            Text(
                                text = recTitle,
                                fontSize = 11.sp,
                                color = GooglePhoneColors.textSecondary(isDark),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = { ContactActions.shareRecording(context, recPath) },
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_share),
                                contentDescription = "Share recording",
                                tint = GooglePhoneColors.highlight(isDark),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
