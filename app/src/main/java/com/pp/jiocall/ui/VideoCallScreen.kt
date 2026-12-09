package com.pp.jiocall.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pp.jiocall.R
import com.pp.jiocall.sip.CallSnapshot
import com.pp.jiocall.sip.CallState
import com.pp.jiocall.ui.components.ContactAvatar
import com.pp.jiocall.ui.components.LocalPreviewSurface
import com.pp.jiocall.ui.components.RemoteVideoSurface
import kotlinx.coroutines.delay

/**
 * The video call page: the far end fills the whole screen, our camera sits in a
 * corner, and the call controls float over a scrim at the bottom — the layout
 * WhatsApp uses for a video call.
 */
@Composable
fun VideoCallScreen(
    call: CallSnapshot,
    callerDisplayName: String,
    photoUri: String?,
    speakerOn: Boolean,
    onToggleCamera: () -> Unit,
    onSwitchToAudioOnly: () -> Unit = {},
    onDismissVideoUpgrade: () -> Unit = {},
    onMute: () -> Unit,
    onSpeaker: () -> Unit,
    onHangup: () -> Unit,
    onMinimize: (() -> Unit)? = null,
) {
    val media = call.videoTarget ?: call.videoMedia
    val haptic = LocalHapticFeedback.current
    var seconds by remember(call.callId) { mutableLongStateOf(0L) }

    LaunchedEffect(call.callId, call.startedAt) {
        while (true) {
            seconds = if (call.startedAt > 0) {
                ((System.currentTimeMillis() - call.startedAt) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            }
            delay(1_000)
        }
    }

    val preConnectStatus = when {
        call.answered -> null
        call.state == CallState.DIALING -> "Calling…"
        call.outgoing && call.state == CallState.RINGING -> "Ringing…"
        else -> "Connecting…"
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (media != null) {
            if (call.videoReceiving) {
                RemoteVideoSurface(media, Modifier.fillMaxSize(), coverSameOrientation = true)
            } else if (call.answered || !call.cameraOn) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        ContactAvatar(name = callerDisplayName, photoUri = photoUri, size = 128.dp)
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = when {
                                preConnectStatus != null -> preConnectStatus
                                call.onHold -> "On hold"
                                else -> "Their camera is off"
                            },
                            color = Color(0xFFCBD5E1),
                            fontSize = 14.sp,
                        )
                    }
                }
            }
        }

        // Keeps the name and the controls readable over any picture.
        Box(
            Modifier
                .fillMaxSize()
                .zIndex(0.5f)
                .background(
                    Brush.verticalGradient(
                        0f to Color(0x99000000),
                        0.22f to Color(0x00000000),
                        0.60f to Color(0x00000000),
                        1f to Color(0xCC000000),
                    ),
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(1f)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(52.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (onMinimize != null) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(Color(0x33000000))
                            .border(1.dp, Color(0x33FFFFFF), CircleShape)
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onMinimize()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_keyboard_arrow_down),
                            contentDescription = "Minimize call",
                            tint = Color.White,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                } else {
                    Spacer(Modifier.size(42.dp))
                }

                if (call.accountTitle.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0x4D000000))
                            .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(16.dp))
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF34A853)),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = call.accountTitle,
                            color = Color(0xFFE2E8F0),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }

                Spacer(Modifier.size(42.dp))
            }

            Spacer(Modifier.weight(1f))

            if (call.videoUpgradeRequested && !call.cameraOn) {
                VideoUpgradePromptBanner(
                    callerName = callerDisplayName,
                    onTurnOnCamera = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggleCamera()
                    },
                    onAudioOnly = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onSwitchToAudioOnly()
                    },
                    onDismiss = onDismissVideoUpgrade,
                )
                Spacer(Modifier.height(14.dp))
            }

            Text(
                text = callerDisplayName,
                fontSize = 26.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                preConnectStatus != null -> Color(0xFF93C5FD)
                                call.onHold -> Color(0xFFFFB74D)
                                else -> Color(0xFF34A853)
                            },
                        ),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = preConnectStatus ?: if (call.onHold) "On hold" else elapsedLabel(seconds),
                    color = Color(0xFFE2E8F0),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            Spacer(Modifier.height(22.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VideoControl(
                    icon = painterResource(if (call.muted) R.drawable.ic_mic_off else R.drawable.ic_mic),
                    label = if (call.muted) "Unmute" else "Mute",
                    active = call.muted,
                    onClick = onMute,
                )
                Spacer(Modifier.width(26.dp))
                VideoControl(
                    icon = painterResource(R.drawable.ic_videocam),
                    label = if (call.cameraOn) "Camera off" else "Camera on",
                    active = !call.cameraOn,
                    onClick = onToggleCamera,
                )
                Spacer(Modifier.width(26.dp))
                VideoControl(
                    icon = painterResource(R.drawable.ic_volume_up),
                    label = "Speaker",
                    active = speakerOn,
                    onClick = onSpeaker,
                )
            }

            Spacer(Modifier.height(20.dp))

            Box(
                modifier = Modifier.fillMaxWidth().padding(bottom = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(68.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFE53935))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onHangup()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_call_end),
                        contentDescription = "End Call",
                        tint = Color.White,
                        modifier = Modifier.size(30.dp),
                    )
                }
            }
        }

        if (call.cameraOn && media != null) {
            val fullScreenPreview = !call.answered && !call.videoReceiving
            val previewAspect by media.previewAspectState.collectAsStateWithLifecycle()
            Box(
                modifier = if (fullScreenPreview) {
                    Modifier
                        .fillMaxSize()
                        .zIndex(0f)
                } else {
                    Modifier
                        .align(Alignment.TopEnd)
                        .zIndex(2f)
                        .padding(top = 84.dp, end = 16.dp)
                        .width(112.dp)
                        .aspectRatio(previewAspect.coerceIn(0.4f, 2.5f))
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0B0B0B))
                        .border(1.dp, Color(0x66FFFFFF), RoundedCornerShape(16.dp))
                },
            ) {
                LocalPreviewSurface(
                    media = media,
                    modifier = Modifier.fillMaxSize(),
                    coverSameOrientation = fullScreenPreview,
                )
            }
        }
    }
}

@Composable
private fun VideoUpgradePromptBanner(
    callerName: String,
    onTurnOnCamera: () -> Unit,
    onAudioOnly: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xB8111827))
            .border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(20.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "$callerName switched to video",
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(Color(0x22FFFFFF))
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "\u2715",
                    color = Color(0xFFCBD5E1),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x24FFFFFF))
                    .border(1.dp, Color(0x36FFFFFF), RoundedCornerShape(14.dp))
                    .clickable(onClick = onAudioOnly)
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Audio only",
                    color = Color(0xFFE2E8F0),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF34A853))
                    .clickable(onClick = onTurnOnCamera)
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Turn on camera",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun VideoControl(
    icon: Painter,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    size: Dp = 58.dp,
) {
    val haptic = LocalHapticFeedback.current
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(if (active) Color(0xFFF1F5F9) else Color(0x33FFFFFF))
                .border(1.dp, Color(0x33FFFFFF), CircleShape)
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onClick()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = icon,
                contentDescription = label,
                tint = if (active) Color(0xFF0F172A) else Color.White,
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = label,
            color = Color(0xFFE2E8F0),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun elapsedLabel(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
