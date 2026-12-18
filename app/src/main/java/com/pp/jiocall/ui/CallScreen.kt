package com.pp.jiocall.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColor
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pp.jiocall.R
import com.pp.jiocall.data.GooglePhoneColors
import com.pp.jiocall.data.PhoneUtils
import com.pp.jiocall.sip.CallQuality
import com.pp.jiocall.sip.CallSnapshot
import com.pp.jiocall.sip.CallState
import com.pp.jiocall.ui.components.ContactAvatar
import com.pp.jiocall.ui.components.IncomingSlideControlBar
import com.pp.jiocall.ui.components.LocalPreviewSurface
import com.pp.jiocall.ui.components.OneUiIncomingAvatarHalo
import com.pp.jiocall.ui.components.RemoteVideoSurface
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val DialpadKeys = listOf(
    listOf('1' to "", '2' to "ABC", '3' to "DEF"),
    listOf('4' to "GHI", '5' to "JKL", '6' to "MNO"),
    listOf('7' to "PQRS", '8' to "TUV", '9' to "WXYZ"),
    listOf('*' to "", '0' to "+", '#' to ""),
)

/**
 * Flagship Phone In-Call Screen.
 *
 * Designed from scratch with:
 * - Immersive gradient background
 * - Top bar with account badge and minimize action
 * - High-res Contact Avatar with pulse halo on incoming calls
 * - Responsive in-call action grid (Mute, Keypad, Speaker, Hold, Record)
 * - Large tactile Floating End Call / Answer / Decline buttons
 * - Dedicated sliding Keypad overlay that never clips or distorts the screen layout
 */
internal fun shouldShowVideoCallScreen(call: CallSnapshot): Boolean =
    !call.finished && (
        (call.videoActive && call.answered) ||
            (call.outgoing && (call.video || call.videoActive)) ||
            (!call.outgoing && call.answering && (call.video || call.videoOffered || call.videoActive))
        )

@Composable
fun CallScreen(
    call: CallSnapshot,
    speakerOn: Boolean,
    onAnswer: () -> Unit,
    onAnswerVideo: () -> Unit = {},
    onAnswerAudio: () -> Unit = {},
    onToggleCamera: () -> Unit = {},
    onSwitchToAudioOnly: () -> Unit = {},
    onDismissVideoUpgrade: () -> Unit = {},
    onHangup: () -> Unit,
    onMute: () -> Unit,
    onHold: () -> Unit,
    onSpeaker: () -> Unit,
    onRecord: () -> Unit = {},
    onSilence: () -> Unit = {},
    onDtmf: (Char) -> Unit,
    onMinimize: (() -> Unit)? = null,
    secondaryCall: CallSnapshot? = null,
    onAnswerWaiting: () -> Unit = {},
    onDeclineWaiting: () -> Unit = {},
    onSwapCalls: () -> Unit = {},
    photoUri: String? = null,
    qualityFlow: StateFlow<CallQuality?>? = null,
) {
    var showKeypad by rememberSaveable(call.callId) { mutableStateOf(false) }
    var dtmfDigits by rememberSaveable(call.callId) { mutableStateOf("") }
    var ringerSilenced by remember(call.callId) { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val formattedNumber = remember(call.number) {
        PhoneUtils.formatForDisplay(call.number).ifEmpty { call.number }
    }
    val callerDisplayName = call.name.ifEmpty { formattedNumber.ifEmpty { "Unknown Caller" } }
    val isIncomingRinging = !call.outgoing && !call.answered && !call.answering && call.state == CallState.RINGING
    val isCallActive = call.answered && call.state == CallState.ACTIVE
    val showControls = call.answered || call.answering || (call.outgoing && (call.state == CallState.DIALING || call.state == CallState.RINGING))

    // A connected video call takes over the whole screen (WhatsApp style) instead
    // of sitting in a panel: the far end fills it, our camera is a corner preview.
    // Direct outgoing video calls and answered incoming video calls enter it
    // right away so they never flash the audio screen first.
    val connectedVideo = call.videoTarget ?: call.videoMedia
    if (connectedVideo != null && shouldShowVideoCallScreen(call)) {
        VideoCallScreen(
            call = call,
            callerDisplayName = callerDisplayName,
            photoUri = photoUri,
            speakerOn = speakerOn,
            onToggleCamera = onToggleCamera,
            onSwitchToAudioOnly = onSwitchToAudioOnly,
            onDismissVideoUpgrade = onDismissVideoUpgrade,
            onMute = onMute,
            onSpeaker = onSpeaker,
            onHold = onHold,
            onRecord = onRecord,
            onDtmf = onDtmf,
            onHangup = onHangup,
            onMinimize = onMinimize,
            secondaryCall = secondaryCall,
            onAnswerWaiting = onAnswerWaiting,
            onDeclineWaiting = onDeclineWaiting,
            onSwapCalls = onSwapCalls,
        )
        return
    }

    // Register only for the audio/video panel, not while VideoCallScreen (which has its own handler) is shown.
    BackHandler(enabled = showKeypad) {
        showKeypad = false
    }

    val callerSeedColor = remember(callerDisplayName) { GooglePhoneColors.getAvatarColor(callerDisplayName) }
    val dynamicTheme = rememberDynamicCallTheme(
        callerAccent = callerSeedColor,
        callState = call.state,
        incomingRinging = isIncomingRinging,
        recording = call.recording,
        speakerOn = speakerOn,
    )

    val backdropTransition = rememberInfiniteTransition(label = "callDynamicBackdrop")
    val driftPrimary by backdropTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 15_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "auroraPrimary",
    )
    val driftSecondary by backdropTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 21_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "auroraSecondary",
    )
    val heroPulse by backdropTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isIncomingRinging || !call.answered) 1900 else 3200,
                easing = FastOutSlowInEasing,
            ),
            repeatMode = RepeatMode.Restart,
        ),
        label = "heroPulse",
    )

    val backdropInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(interactionSource = backdropInteraction, indication = null) {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            }
            .drawBehind {
                // Deep caller-adaptive vertical canvas + living slowly drifting aurora mesh orbs.
                drawRect(
                    Brush.verticalGradient(
                        colors = listOf(
                            dynamicTheme.bgTop,
                            dynamicTheme.bgMid,
                            dynamicTheme.bgBottom,
                        ),
                    ),
                )
                val w = size.width
                val h = size.height
                val maxDim = size.maxDimension

                val orb1Center = Offset(
                    x = w * (0.52f + 0.16f * sin(driftPrimary)),
                    y = h * (0.22f + 0.08f * cos(driftPrimary)),
                )
                drawRect(
                    Brush.radialGradient(
                        colors = listOf(dynamicTheme.orbPrimary, Color.Transparent),
                        center = orb1Center,
                        radius = maxDim * 0.72f,
                    ),
                )

                val orb2Center = Offset(
                    x = w * (0.24f + 0.18f * cos(driftSecondary)),
                    y = h * (0.76f + 0.08f * sin(driftSecondary)),
                )
                drawRect(
                    Brush.radialGradient(
                        colors = listOf(dynamicTheme.orbSecondary, Color.Transparent),
                        center = orb2Center,
                        radius = maxDim * 0.78f,
                    ),
                )

                val orb3Center = Offset(
                    x = w * (0.82f + 0.12f * sin(driftPrimary + 1.9f)),
                    y = h * (0.48f + 0.10f * cos(driftSecondary + 1.1f)),
                )
                drawRect(
                    Brush.radialGradient(
                        colors = listOf(dynamicTheme.orbAccent, Color.Transparent),
                        center = orb3Center,
                        radius = maxDim * 0.60f,
                    ),
                )

                // Subtle atmospheric sheen separating the caller hero and control deck without hard seams.
                drawRect(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            dynamicTheme.horizonSheen,
                            Color.Transparent,
                        ),
                        startY = h * 0.35f,
                        endY = h * 0.88f,
                    ),
                )
            },
    ) {
        // --- 1. Main In-Call Content ---
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            val compact = maxHeight < 755.dp || LocalDensity.current.fontScale > 1.15f
            val veryCompact = maxHeight < 580.dp
            val scrollState = rememberScrollState()

            Column(
                modifier = (if (veryCompact) {
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                } else {
                    Modifier.fillMaxSize()
                }).padding(horizontal = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Top Bar: Minimize button + Account Pill
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (compact) 44.dp else 52.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                if (onMinimize != null && !isIncomingRinging && call.state != CallState.ENDED && call.state != CallState.FAILED) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(Color(0x1EFFFFFF))
                            .border(1.dp, Color(0x30FFFFFF), CircleShape)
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

                // Account / SIP line badge
                if (call.accountTitle.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0x1EFFFFFF))
                            .border(1.dp, lerp(Color(0x32FFFFFF), dynamicTheme.accent, 0.35f), RoundedCornerShape(18.dp))
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val dotColor = when {
                            call.recording -> Color(0xFFEF4444)
                            call.state == CallState.HELD -> Color(0xFFFBBF24)
                            else -> Color(0xFF34D399)
                        }
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = call.accountTitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFFF1F5F9),
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                } else {
                    Spacer(Modifier.width(1.dp))
                }

                Spacer(Modifier.size(42.dp))
            }

            // --- Live video (in-card preview fallback if VideoCallScreen is not active) ---
            val videoMedia = call.videoTarget ?: call.videoMedia
            if (call.videoActive && videoMedia != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color.Black)
                        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(20.dp)),
                ) {
                    if (call.videoReceiving) {
                        RemoteVideoSurface(videoMedia, Modifier.fillMaxSize())
                    } else {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = "Video paused",
                                color = Color(0xFF94A3B8),
                                fontSize = 13.sp,
                            )
                        }
                    }
                    if (call.cameraOn) {
                        val previewAspect by videoMedia.previewAspectState.collectAsStateWithLifecycle()
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(10.dp)
                                .width(88.dp)
                                .aspectRatio(previewAspect.coerceIn(0.4f, 2.5f))
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF0B0B0B))
                                .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(12.dp)),
                        ) {
                            LocalPreviewSurface(videoMedia, Modifier.fillMaxSize())
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0x66000000),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(10.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onToggleCamera()
                            },
                    ) {
                        Text(
                            text = if (call.cameraOn) "Camera off" else "Camera on",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            // Content sits lower on a ringing screen so the caller block and the answer
            // handles are not separated by a dead band of empty gradient.
            if (veryCompact) {
                Spacer(Modifier.height(10.dp))
            } else {
                Spacer(Modifier.weight(if (isIncomingRinging) 0.56f else 0.48f))
            }

            // Contact Avatar with dynamic caller aura + live state breathing halo
            val haloContainerSize = when {
                veryCompact -> 108.dp
                compact -> if (isIncomingRinging) 134.dp else 124.dp
                else -> if (isIncomingRinging) 168.dp else 152.dp
            }
            Box(
                modifier = Modifier.size(haloContainerSize),
                contentAlignment = Alignment.Center,
            ) {
                if (isIncomingRinging) {
                    OneUiIncomingAvatarHalo(
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (call.state != CallState.ENDED && call.state != CallState.FAILED) {
                    val haloTint = when {
                        call.recording -> Color(0xFFEF4444)
                        call.state == CallState.HELD -> Color(0xFFF59E0B)
                        else -> dynamicTheme.accent
                    }
                    val isPulsingRing = !call.answered || call.recording
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val baseRadius = size.minDimension * 0.34f
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(haloTint.copy(alpha = 0.40f), Color.Transparent),
                                center = center,
                                radius = size.minDimension * 0.54f,
                            ),
                            radius = size.minDimension * 0.54f,
                            center = center,
                        )
                        if (isPulsingRing) {
                            val p1 = heroPulse
                            val p2 = (heroPulse + 0.5f) % 1f
                            drawCircle(
                                color = haloTint.copy(alpha = (1f - p1) * 0.48f),
                                radius = baseRadius + size.minDimension * 0.17f * p1,
                                center = center,
                                style = Stroke(width = 2.dp.toPx()),
                            )
                            drawCircle(
                                color = haloTint.copy(alpha = (1f - p2) * 0.32f),
                                radius = baseRadius + size.minDimension * 0.17f * p2,
                                center = center,
                                style = Stroke(width = 1.5.dp.toPx()),
                            )
                        } else {
                            val breathe = 0.5f + 0.5f * sin(heroPulse * (2.0 * PI).toFloat())
                            drawCircle(
                                color = haloTint.copy(alpha = 0.18f + 0.16f * breathe),
                                radius = baseRadius + (8.dp + 5.dp * breathe).toPx(),
                                center = center,
                                style = Stroke(width = 1.5.dp.toPx()),
                            )
                        }
                    }
                }

                val avatarSize = when {
                    veryCompact -> 80.dp
                    compact -> if (isIncomingRinging) 96.dp else 88.dp
                    else -> if (isIncomingRinging) 114.dp else 108.dp
                }
                val ringColor = when {
                    isIncomingRinging -> Color(0x9934D399)
                    call.recording -> Color(0xAAEF4444)
                    call.state == CallState.HELD -> Color(0x99FBBF24)
                    else -> lerp(Color(0x66FFFFFF), dynamicTheme.accent, 0.55f)
                }
                Box(
                    modifier = Modifier
                        .size(avatarSize + 6.dp)
                        .clip(CircleShape)
                        .background(Color(0x18FFFFFF))
                        .border(2.dp, ringColor, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    ContactAvatar(
                        name = callerDisplayName,
                        photoUri = photoUri,
                        size = avatarSize,
                    )
                }
            }

            Spacer(Modifier.height(if (compact) 10.dp else 14.dp))

            // Caller Name
            Text(
                text = callerDisplayName,
                fontSize = when {
                    compact -> if (isIncomingRinging) 27.sp else 25.sp
                    else -> if (isIncomingRinging) 31.sp else 29.sp
                },
                fontWeight = if (isIncomingRinging) FontWeight.Bold else FontWeight.SemiBold,
                letterSpacing = (-0.3).sp,
                color = Color.White,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            // Phone Number (if different from name)
            if (call.name.isNotBlank() &&
                formattedNumber.isNotBlank() &&
                !call.name.trim().equals(formattedNumber.trim(), ignoreCase = true)
            ) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = formattedNumber,
                    fontSize = if (compact) 14.sp else 15.sp,
                    color = Color(0xFFCBD5E1),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(if (compact) 8.dp else 10.dp))

            // Call Status / 1Hz Isolated Elapsed Timer + Codec Badge Row
            CallStatusRow(
                call = call,
                isCallActive = isCallActive,
                accentColor = dynamicTheme.accent,
                qualityFlow = qualityFlow,
            )

            if (secondaryCall != null) {
                Spacer(Modifier.height(if (compact) 10.dp else 14.dp))
                SecondaryCallBanner(
                    other = secondaryCall,
                    onAnswerWaiting = onAnswerWaiting,
                    onDeclineWaiting = onDeclineWaiting,
                    onSwapCalls = onSwapCalls,
                )
            }

            if (veryCompact) {
                Spacer(Modifier.height(12.dp))
            } else {
                Spacer(Modifier.weight(if (isIncomingRinging) 0.44f else 0.52f))
            }

            if (isCallActive && !call.videoActive) {
                Row(
                    modifier = Modifier
                        .padding(bottom = if (compact) 8.dp else 12.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(lerp(Color(0xAA0C1220), dynamicTheme.accent, 0.10f))
                        .border(1.dp, lerp(Color(0x2EFFFFFF), dynamicTheme.accent, 0.36f), RoundedCornerShape(22.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onToggleCamera()
                        }
                        .padding(horizontal = 16.dp, vertical = if (compact) 7.dp else 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_videocam),
                        contentDescription = null,
                        tint = lerp(Color.White, dynamicTheme.accent, 0.40f),
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Turn on video",
                        color = Color(0xFFF1F5F9),
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            // Smooth crossfade between Incoming Ringing pills and One UI / iOS Frosted Glass Panel
            AnimatedContent(
                targetState = isIncomingRinging to showControls,
                transitionSpec = {
                    ((fadeIn(animationSpec = tween(200)) + scaleIn(initialScale = 0.96f, animationSpec = tween(200)))
                        .togetherWith(fadeOut(animationSpec = tween(140))))
                        .using(SizeTransform(clip = false))
                },
                label = "callControlsMode",
            ) { (incomingMode, controlsVisible) ->
                if (incomingMode) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(22.dp))
                                    .background(if (ringerSilenced) Color(0x28FFFFFF) else Color(0x1CFFFFFF))
                                    .border(1.dp, Color(0x32FFFFFF), RoundedCornerShape(22.dp))
                                    .clickable(
                                        enabled = !ringerSilenced,
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = ripple(bounded = true),
                                    ) {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        ringerSilenced = true
                                        onSilence()
                                    }
                                    .padding(horizontal = 18.dp, vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (ringerSilenced) "Ringer silenced" else "Silence ringer",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (ringerSilenced) Color(0xFFAAB4C4) else Color(0xFFF1F5F9),
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(22.dp))
                                    .background(if (speakerOn) Color(0x383B82F6) else Color(0x1CFFFFFF))
                                    .border(
                                        1.dp,
                                        if (speakerOn) Color(0x8893C5FD) else Color(0x32FFFFFF),
                                        RoundedCornerShape(22.dp),
                                    )
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = ripple(bounded = true),
                                    ) {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onSpeaker()
                                    }
                                    .padding(horizontal = 18.dp, vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_volume_up),
                                        contentDescription = null,
                                        tint = if (speakerOn) Color(0xFF93C5FD) else Color(0xFFF1F5F9),
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = if (speakerOn) "Speaker on" else "Speaker",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (speakerOn) Color(0xFF93C5FD) else Color(0xFFF1F5F9),
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                    }
                } else if (controlsVisible) {
                    CallControlsGlassPanel(
                        call = call,
                        speakerOn = speakerOn,
                        accentColor = dynamicTheme.accent,
                        compact = compact,
                        onMute = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onMute()
                        },
                        onKeypad = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            showKeypad = true
                        },
                        onSpeaker = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onSpeaker()
                        },
                        onHold = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onHold()
                        },
                        onRecord = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onRecord()
                        },
                        onHangup = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onHangup()
                        },
                        modifier = Modifier.padding(bottom = if (compact) 10.dp else 16.dp),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 24.dp, bottom = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CallFabButton(
                            icon = painterResource(R.drawable.ic_call_end),
                            backgroundColor = Color(0xFFE53935),
                            contentDescription = "End Call",
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onHangup()
                            },
                        )
                    }
                }
            }

            if (isIncomingRinging) {
                androidx.compose.runtime.key(call.callId) {
                    // Incoming video calls answer with video via the main slide handle,
                    // with a pill above it to decline video and answer audio-only.
                    if (call.videoOffered) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = Color(0x28FFFFFF),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0x45FFFFFF)),
                            modifier = Modifier
                                .padding(bottom = 10.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onAnswerAudio()
                                },
                        ) {
                            Text(
                                text = "Answer audio only",
                                color = Color(0xFFF1F5F9),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 9.dp),
                            )
                        }
                    }
                    IncomingSlideControlBar(
                        onDecline = onHangup,
                        onAnswer = {
                            if (call.videoOffered) onAnswerVideo() else onAnswer()
                        },
                        modifier = Modifier.padding(bottom = 18.dp),
                    )
                }
            }
            }
        }

        // --- 2. Sliding In-Call DTMF Keypad Overlay ---
        AnimatedVisibility(
            visible = showKeypad,
            enter = slideInVertically(
                initialOffsetY = { it / 2 },
                animationSpec = spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow),
            ) + scaleIn(initialScale = 0.96f, animationSpec = tween(220)) + fadeIn(animationSpec = tween(200)),
            exit = slideOutVertically(
                targetOffsetY = { it / 2 },
                animationSpec = tween(220, easing = FastOutSlowInEasing),
            ) + fadeOut(animationSpec = tween(160)),
        ) {
            val keypadBackdropInteraction = remember { MutableInteractionSource() }
            Surface(
                color = dynamicTheme.bgBottom.copy(alpha = 0.94f),
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(interactionSource = keypadBackdropInteraction, indication = null) {
                        focusManager.clearFocus(force = true)
                        keyboardController?.hide()
                    }
                    .drawBehind {
                        drawRect(
                            Brush.radialGradient(
                                colors = listOf(dynamicTheme.orbPrimary.copy(alpha = 0.35f), Color.Transparent),
                                center = Offset(size.width * 0.5f, size.height * 0.16f),
                                radius = size.maxDimension * 0.65f,
                            ),
                        )
                    },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Keypad Header: Hide button on left + Title
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                showKeypad = false
                            },
                            modifier = Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(Color(0x1CFFFFFF))
                                .border(1.dp, Color(0x2EFFFFFF), CircleShape),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_keyboard_arrow_down),
                                contentDescription = "Hide keypad",
                                tint = Color.White,
                                modifier = Modifier.size(24.dp),
                            )
                        }

                        Text(
                            text = "Keypad",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White,
                        )

                        // Clear dialed digits button if not empty
                        if (dtmfDigits.isNotEmpty()) {
                            IconButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    dtmfDigits = ""
                                },
                                modifier = Modifier.size(42.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_backspace),
                                    contentDescription = "Clear",
                                    tint = Color(0xFF9AA0A6),
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        } else {
                            Spacer(Modifier.size(42.dp))
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    // Dialed Digits Display Field
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = dtmfDigits.ifEmpty { "Touch digits for IVR" },
                            fontSize = if (dtmfDigits.isEmpty()) 16.sp else 30.sp,
                            fontWeight = if (dtmfDigits.isEmpty()) FontWeight.Normal else FontWeight.Bold,
                            color = if (dtmfDigits.isEmpty()) Color(0xFF5F6368) else Color.White,
                            letterSpacing = if (dtmfDigits.isEmpty()) 0.sp else 4.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Spacer(Modifier.height(16.dp))

                    // 12 Dialpad Keys (1 to 9, *, 0, #)
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        DialpadKeys.forEach { row ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                row.forEach { (digit, letters) ->
                                    KeypadDialButton(
                                        digit = digit,
                                        letters = letters,
                                        onClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            dtmfDigits += digit
                                            onDtmf(digit)
                                        },
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.weight(1f))

                    // Keypad Bottom Actions: End Call FAB + Hide Button
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 20.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // "Hide" pill button
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(24.dp))
                                .background(Color(0x1CFFFFFF))
                                .border(1.dp, Color(0x2EFFFFFF), RoundedCornerShape(24.dp))
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    showKeypad = false
                                }
                                .padding(horizontal = 24.dp, vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Hide keypad",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFF8AB4F8),
                            )
                        }

                        // Prominent End Call button inside keypad
                        CallFabButton(
                            icon = painterResource(R.drawable.ic_call_end),
                            backgroundColor = Color(0xFFE53935),
                            contentDescription = "End Call",
                            size = 64.dp,
                            iconSize = 30.dp,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onHangup()
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Isolated 1Hz status/timer row so elapsed-second ticks never recompose the backdrop or control panel.
 */
@Composable
private fun CallStatusRow(
    call: CallSnapshot,
    isCallActive: Boolean,
    accentColor: Color,
    qualityFlow: StateFlow<CallQuality?>?,
) {
    var elapsedSeconds by remember(call.callId, call.startedAt) {
        mutableLongStateOf(
            if (call.startedAt > 0) ((System.currentTimeMillis() - call.startedAt) / 1000L).coerceAtLeast(0L) else 0L,
        )
    }
    LaunchedEffect(call.startedAt, call.state) {
        while (call.state == CallState.ACTIVE || call.state == CallState.HELD) {
            elapsedSeconds = if (call.startedAt > 0) (System.currentTimeMillis() - call.startedAt) / 1000 else 0
            delay(1_000)
        }
    }

    val liveQuality = qualityFlow?.collectAsStateWithLifecycle()?.value
    val displayQuality = liveQuality ?: call.quality
    val showNoRemoteAudio = call.state == CallState.ACTIVE &&
        !call.onHold &&
        elapsedSeconds >= 6L &&
        displayQuality?.packetsRx == 0L

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (isCallActive) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .drawBehind {
                            drawCircle(
                                color = Color(0x5534D399),
                                radius = size.minDimension * 0.9f,
                            )
                        }
                        .clip(CircleShape)
                        .background(Color(0xFF34D399)),
                )
                Spacer(Modifier.width(8.dp))
            }

            val statusText = when {
                call.state == CallState.DIALING -> "Calling…"
                call.state == CallState.RINGING && !call.outgoing && call.answering -> "Connecting…"
                call.state == CallState.RINGING -> when {
                    call.outgoing -> "Ringing…"
                    call.videoOffered -> "Incoming video call"
                    else -> "Incoming call"
                }
                call.state == CallState.HELD -> "Call on hold"
                call.state == CallState.ACTIVE -> {
                    val m = elapsedSeconds / 60
                    val s = elapsedSeconds % 60
                    String.format(java.util.Locale.US, "%02d:%02d", m, s)
                }
                call.state == CallState.ENDED -> "Call ended"
                call.state == CallState.FAILED -> call.error ?: "Call failed"
                else -> ""
            }

            val statusColor = when {
                call.state == CallState.ACTIVE -> Color(0xFFF8FAFC)
                call.state == CallState.HELD -> Color(0xFFFBBF24)
                call.state == CallState.FAILED -> Color(0xFFFCA5A5)
                call.state == CallState.ENDED -> Color(0xFF94A3B8)
                // Ringing incoming is green to match the halo and answer handle.
                call.state == CallState.RINGING && !call.outgoing && !call.answering -> Color(0xFF6EE7B7)
                else -> lerp(Color(0xFF93C5FD), accentColor, 0.40f)
            }

            Text(
                text = statusText,
                fontSize = 17.sp,
                fontWeight = if (isCallActive) FontWeight.SemiBold else FontWeight.Medium,
                color = statusColor,
            )

            CallCodecBadge(
                isCallActive = isCallActive,
                accentColor = accentColor,
                fallback = call.quality,
                qualityFlow = qualityFlow,
            )
        }

        if (showNoRemoteAudio) {
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x33F59E0B))
                    .border(1.dp, Color(0x66FBBF24), RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 3.dp),
            ) {
                Text(
                    text = "No remote audio",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xFFFDE68A),
                )
            }
        }
    }
}

/**
 * Floating One UI / Material You style translucent frosted-glass control card tinted softly
 * by the active caller/state accent while keeping zero per-frame shader overhead.
 */
@Composable
private fun CallControlsGlassPanel(
    call: CallSnapshot,
    speakerOn: Boolean,
    accentColor: Color,
    compact: Boolean = false,
    onMute: () -> Unit,
    onKeypad: () -> Unit,
    onSpeaker: () -> Unit,
    onHold: () -> Unit,
    onRecord: () -> Unit,
    onHangup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val glassFill = remember(accentColor) {
        Brush.verticalGradient(
            colors = listOf(
                lerp(Color(0xB80E1525), accentColor, 0.08f),
                Color(0xCC090D18),
                Color(0xE005070E),
            ),
        )
    }
    val glassBorder = remember(accentColor) {
        Brush.verticalGradient(
            colors = listOf(
                lerp(Color(0x34FFFFFF), accentColor, 0.22f),
                Color(0x14FFFFFF),
                Color(0x1CFFFFFF),
            ),
        )
    }
    val panelShape = remember { RoundedCornerShape(34.dp) }
    val actionSize = if (compact) 52.dp else 58.dp
    val actionIconSize = if (compact) 23.dp else 25.dp

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(panelShape)
            .background(glassFill)
            .border(1.dp, glassBorder, panelShape)
            .padding(horizontal = 16.dp, vertical = if (compact) 16.dp else 22.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Row 1: Mute | Keypad | Speaker
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                CallActionButton(
                    icon = painterResource(if (call.muted) R.drawable.ic_mic_off else R.drawable.ic_mic),
                    label = if (call.muted) "Muted" else "Mute",
                    active = call.muted,
                    buttonSize = actionSize,
                    iconSize = actionIconSize,
                    onClick = onMute,
                )
                CallActionButton(
                    icon = painterResource(R.drawable.ic_dialpad),
                    label = "Keypad",
                    active = false,
                    buttonSize = actionSize,
                    iconSize = actionIconSize,
                    onClick = onKeypad,
                )
                CallActionButton(
                    icon = painterResource(R.drawable.ic_volume_up),
                    label = if (speakerOn) "Speaker on" else "Speaker",
                    active = speakerOn,
                    activeColor = Color(0xFF93C5FD),
                    activeContentColor = Color(0xFF0A1E3D),
                    buttonSize = actionSize,
                    iconSize = actionIconSize,
                    onClick = onSpeaker,
                )
            }

            Spacer(Modifier.height(if (compact) 12.dp else 16.dp))

            // Row 2: Hold | Record
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                CallActionButton(
                    icon = painterResource(if (call.onHold) R.drawable.ic_play_arrow else R.drawable.ic_pause),
                    label = if (call.onHold) "Unhold" else "Hold",
                    active = call.onHold,
                    enabled = call.answered,
                    activeColor = Color(0xFFFDE68A),
                    activeContentColor = Color(0xFF451A03),
                    buttonSize = actionSize,
                    iconSize = actionIconSize,
                    onClick = onHold,
                )
                CallActionButton(
                    icon = painterResource(R.drawable.ic_record),
                    label = if (call.recording) "Recording" else "Record",
                    active = call.recording,
                    enabled = call.answered,
                    activeColor = Color(0xFFD93025),
                    activeContentColor = Color.White,
                    buttonSize = actionSize,
                    iconSize = actionIconSize,
                    onClick = onRecord,
                )
            }

            Spacer(Modifier.height(if (compact) 14.dp else 22.dp))

            CallFabButton(
                icon = painterResource(R.drawable.ic_call_end),
                backgroundColor = Color(0xFFE53935),
                contentDescription = "End Call",
                size = if (compact) 64.dp else 70.dp,
                iconSize = if (compact) 29.dp else 32.dp,
                onClick = onHangup,
            )
        }
    }
}

/**
 * Standard Phone Circular Action Button inside the frosted-glass panel (Mute, Speaker, Keypad, Hold, Record).
 */
@Composable
private fun CallActionButton(
    icon: Painter,
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    activeColor: Color = Color(0xFFF1F5F9),
    activeContentColor: Color = Color(0xFF0F172A),
    buttonSize: androidx.compose.ui.unit.Dp = 58.dp,
    iconSize: androidx.compose.ui.unit.Dp = 25.dp,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.90f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "actionScale",
    )
    val transition = updateTransition(targetState = active, label = "actionState")
    val containerColor by transition.animateColor(
        transitionSpec = { tween(180) },
        label = "actionBg",
    ) { isActive -> if (isActive) activeColor else Color(0x16FFFFFF) }
    val iconColor = if (active) activeContentColor else Color(0xFFF8FAFC)
    val borderColor = if (active) activeColor else Color(0x24FFFFFF)
    val textColor = if (active) Color.White else Color(0xFFE2E8F0)

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(84.dp)
            .alpha(if (enabled) 1f else 0.42f),
    ) {
        Box(
            modifier = Modifier
                .size(buttonSize)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .drawBehind {
                    if (active) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(activeColor.copy(alpha = 0.42f), Color.Transparent),
                                radius = size.minDimension * 0.72f,
                            ),
                            radius = size.minDimension * 0.72f,
                        )
                    }
                }
                .clip(CircleShape)
                .background(containerColor)
                .border(1.dp, borderColor, CircleShape)
                .clickable(
                    enabled = enabled,
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = icon,
                contentDescription = label,
                tint = iconColor,
                modifier = Modifier.size(iconSize),
            )
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = label,
            fontSize = 12.sp,
            color = textColor,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Floating Action Button for Call Management (Hangup, Answer, Decline).
 */
@Composable
private fun CallFabButton(
    icon: Painter,
    backgroundColor: Color,
    contentDescription: String,
    size: androidx.compose.ui.unit.Dp = 76.dp,
    iconSize: androidx.compose.ui.unit.Dp = 36.dp,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.90f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "fabScale",
    )
    Box(
        modifier = Modifier
            .size(size)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .drawBehind {
                val glowRadius = this.size.minDimension * 0.76f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(backgroundColor.copy(alpha = 0.48f), Color.Transparent),
                        radius = glowRadius,
                    ),
                    radius = glowRadius,
                )
            }
            .clip(CircleShape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        lerp(backgroundColor, Color.White, 0.12f),
                        backgroundColor,
                    ),
                ),
            )
            .border(1.dp, Color(0x40FFFFFF), CircleShape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = icon,
            contentDescription = contentDescription,
            tint = Color.White,
            modifier = Modifier.size(iconSize),
        )
    }
}

/**
 * Clean In-Call Keypad Button with 120Hz RenderThread ripple (0 Compose animation overhead).
 */
@Composable
private fun KeypadDialButton(
    digit: Char,
    letters: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(width = 86.dp, height = 62.dp)
            .clip(RoundedCornerShape(31.dp))
            .background(Color(0x18FFFFFF))
            .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(31.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = true, color = Color(0xFF8AB4F8)),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = digit.toString(),
                fontSize = 24.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White,
            )
            if (letters.isNotEmpty()) {
                Text(
                    text = letters,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Normal,
                    color = Color(0xFF9AA0A6),
                    letterSpacing = 1.sp,
                )
            }
        }
    }
}

@Composable
internal fun SecondaryCallBanner(
    other: CallSnapshot,
    onAnswerWaiting: () -> Unit,
    onDeclineWaiting: () -> Unit,
    onSwapCalls: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val name = other.name.ifEmpty { other.number.ifEmpty { "Second Call" } }
    val isWaiting = !other.outgoing && other.state == CallState.RINGING
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0x1EFFFFFF))
            .border(1.dp, Color(0x30FFFFFF), RoundedCornerShape(20.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = when {
                    isWaiting -> "Incoming call waiting…"
                    other.state == CallState.HELD -> "On hold"
                    else -> "Active"
                },
                fontSize = 12.sp,
                color = if (isWaiting) Color(0xFF81C995) else Color(0xFFFFB74D),
            )
        }
        if (isWaiting) {
            Box(
                modifier = Modifier
                    .semantics { contentDescription = "Decline waiting call" }
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0x38E53935))
                    .border(1.dp, Color(0x66E53935), RoundedCornerShape(16.dp))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(bounded = true, color = Color(0xFFF28B82)),
                    ) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onDeclineWaiting()
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Decline",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFF28B82),
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .semantics { contentDescription = "Hold and answer waiting call" }
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF34A853))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(bounded = true, color = Color.White),
                    ) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onAnswerWaiting()
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Hold & Answer",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
            }
        } else {
            Text(
                text = "Swap",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF8AB4F8),
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x288AB4F8))
                    .clickable(onClick = onSwapCalls)
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }
    }
}

@Composable
private fun CallCodecBadge(
    isCallActive: Boolean,
    accentColor: Color,
    fallback: CallQuality?,
    qualityFlow: StateFlow<CallQuality?>?,
) {
    val live = qualityFlow?.collectAsStateWithLifecycle()?.value
    val q = live ?: fallback
    if (isCallActive && q != null) {
        Spacer(Modifier.width(10.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(lerp(Color(0x990D1424), accentColor, 0.14f))
                .border(1.dp, lerp(Color(0x2EFFFFFF), accentColor, 0.38f), RoundedCornerShape(10.dp))
                .padding(horizontal = 9.dp, vertical = 3.dp),
        ) {
            Text(
                text = if (q.isHdVoice) "HD" else q.codec,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = lerp(Color.White, accentColor, 0.35f),
            )
        }
    }
}

private data class DynamicCallPalette(
    val accent: Color,
    val bgTop: Color,
    val bgMid: Color,
    val bgBottom: Color,
    val orbPrimary: Color,
    val orbSecondary: Color,
    val orbAccent: Color,
    val horizonSheen: Color,
)

@Composable
private fun rememberDynamicCallTheme(
    callerAccent: Color,
    callState: CallState,
    incomingRinging: Boolean,
    recording: Boolean,
    speakerOn: Boolean,
): DynamicCallPalette {
    val targetAccent = when {
        incomingRinging -> Color(0xFF34D399)
        callState == CallState.HELD -> Color(0xFFFBBF24)
        callState == CallState.FAILED -> Color(0xFFF87171)
        callState == CallState.ENDED -> Color(0xFF94A3B8)
        else -> lerp(callerAccent, Color(0xFF7FCFFF), 0.35f)
    }
    val targetBgTop = when {
        incomingRinging -> lerp(Color(0xFF071A11), callerAccent, 0.05f)
        callState == CallState.HELD -> Color(0xFF1A1106)
        callState == CallState.FAILED -> Color(0xFF1C080C)
        callState == CallState.ENDED -> Color(0xFF0B0E16)
        else -> lerp(Color(0xFF0A1224), callerAccent, 0.09f)
    }
    val targetBgMid = when {
        incomingRinging -> Color(0xFF05110B)
        callState == CallState.HELD -> Color(0xFF100A04)
        callState == CallState.FAILED -> Color(0xFF120508)
        callState == CallState.ENDED -> Color(0xFF070A10)
        else -> lerp(Color(0xFF070C18), callerAccent, 0.05f)
    }
    val targetBgBottom = when {
        incomingRinging -> Color(0xFF030805)
        callState == CallState.HELD -> Color(0xFF060402)
        callState == CallState.FAILED -> Color(0xFF070304)
        callState == CallState.ENDED -> Color(0xFF04060A)
        else -> Color(0xFF04060D)
    }
    val targetOrbPrimary = when {
        incomingRinging -> Color(0x2834D399)
        callState == CallState.HELD -> Color(0x28F59E0B)
        callState == CallState.FAILED -> Color(0x2AEF4444)
        callState == CallState.ENDED -> Color(0x1A64748B)
        speakerOn -> lerp(callerAccent, Color(0xFF38BDF8), 0.35f).copy(alpha = 0.20f)
        else -> callerAccent.copy(alpha = 0.18f)
    }
    val targetOrbSecondary = when {
        recording -> Color(0x24EF4444)
        incomingRinging -> Color(0x1C10B981)
        callState == CallState.HELD -> Color(0x1CFB923C)
        callState == CallState.FAILED -> Color(0x1E991B1B)
        callState == CallState.ENDED -> Color(0x12475569)
        else -> lerp(callerAccent, Color(0xFF6366F1), 0.50f).copy(alpha = 0.15f)
    }
    val targetOrbAccent = when {
        incomingRinging -> Color(0x146EE7B7)
        callState == CallState.HELD -> Color(0x14FDE68A)
        callState == CallState.FAILED -> Color(0x14FCA5A5)
        callState == CallState.ENDED -> Color(0x0E64748B)
        else -> lerp(callerAccent, Color(0xFF38BDF8), 0.45f).copy(alpha = if (speakerOn) 0.14f else 0.10f)
    }
    val targetSheen = when {
        incomingRinging -> Color(0x0834D399)
        callState == CallState.HELD -> Color(0x08F59E0B)
        else -> targetAccent.copy(alpha = if (speakerOn) 0.05f else 0.03f)
    }

    val colorSpec = tween<Color>(durationMillis = 550, easing = FastOutSlowInEasing)
    val accent by animateColorAsState(targetAccent, colorSpec, label = "dynAccent")
    val bgTop by animateColorAsState(targetBgTop, colorSpec, label = "dynBgTop")
    val bgMid by animateColorAsState(targetBgMid, colorSpec, label = "dynBgMid")
    val bgBottom by animateColorAsState(targetBgBottom, colorSpec, label = "dynBgBottom")
    val orbPrimary by animateColorAsState(targetOrbPrimary, colorSpec, label = "dynOrb1")
    val orbSecondary by animateColorAsState(targetOrbSecondary, colorSpec, label = "dynOrb2")
    val orbAccent by animateColorAsState(targetOrbAccent, colorSpec, label = "dynOrb3")
    val horizonSheen by animateColorAsState(targetSheen, colorSpec, label = "dynSheen")

    return DynamicCallPalette(
        accent = accent,
        bgTop = bgTop,
        bgMid = bgMid,
        bgBottom = bgBottom,
        orbPrimary = orbPrimary,
        orbSecondary = orbSecondary,
        orbAccent = orbAccent,
        horizonSheen = horizonSheen,
    )
}
