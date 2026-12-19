package com.pp.jiocall.sip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Coordinates the Android communication audio session for a single call:
 *
 * 1. Waits for `CallService` foreground service promotion (`phoneCall|microphone`)
 *    when `targetSdk >= 34` so Android/OEM policy does not zero-mute mic frames.
 * 2. Acquires `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` (fallback `GAIN_TRANSIENT`)
 *    with `USAGE_VOICE_COMMUNICATION` + `CONTENT_TYPE_SPEECH`.
 * 3. Explicitly clears `AudioManager.isMicrophoneMute`.
 * 4. Switches `AudioManager.mode = MODE_IN_COMMUNICATION` and waits via
 *    `OnModeChangedListener` (API 31+, Baresip pattern) until the HAL confirms
 *    communication mode before `AudioRecord`/`AudioTrack` open.
 * 5. Monitors system mic mute (`ACTION_MICROPHONE_MUTE_CHANGED`), recording silencing
 *    (`AudioRecordingCallback`), mode preemption, and audio focus regain so mic
 *    capture recovers automatically after concurrent SIM calls/mutes or in-app mute/hold.
 * 6. Routes Earpiece / Speaker / Wired Headset / Bluetooth SCO/BLE and restores
 *    normal mode + focus cleanly on release.
 */
internal class CallAudioController(
    private val context: Context,
    private val onMicRecoveryNeeded: ((forceReopenDevice: Boolean) -> Unit)? = null,
) {

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val released = AtomicBoolean(false)
    private var focusRequest: AudioFocusRequest? = null
    private var commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var modeWatcher: AudioManager.OnModeChangedListener? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null
    private var micMuteReceiver: BroadcastReceiver? = null
    @Volatile private var speakerPreferred: Boolean = false
    @Volatile private var boostedEarpieceVolume: Boolean = false
    @Volatile private var boostedSpeakerVolume: Boolean = false
    @Volatile private var sessionToken: Long = 0L
    @Volatile private var lostAudioFocus: Boolean = false
    @Volatile private var wasClientSilenced: Boolean = false
    @Volatile private var hardwareMicMutedObserved: Boolean = false
    @Volatile private var modeInterrupted: Boolean = false
    @Volatile private var pendingDeviceReopen: Boolean = false
    @Volatile private var lastObservedMode: Int = AudioManager.MODE_NORMAL
    private val lastRecoveryNotifyMs = AtomicLong(0L)

    fun acquireSession(speakerOn: Boolean) {
        speakerPreferred = speakerOn
        val am = audioManager ?: run {
            sessionToken = claimBaseline(mode = -1, voiceVol = -1, musicVol = -1)
            return
        }

        // 1. Wait for Foreground Service microphone capability (Android 14-17)
        CallService.awaitMicrophoneForeground(context, timeoutMs = 1200L)

        // 2. Request exclusive VoIP audio focus so no media/other call hijacks mic
        requestAudioFocus(am, forceRefresh = false)

        // 3. Ensure system microphone mute is explicitly cleared & capture/boost streams without losing the process-wide pre-call baseline
        runCatching { am.isMicrophoneMute = false }
        var claimed = false
        runCatching {
            val maxVoice = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val curVoice = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            val maxMusic = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val curMusic = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val targetMusic = (maxMusic * 0.85f).roundToInt().coerceIn(1, maxMusic.coerceAtLeast(1))
            val curMode = am.mode
            sessionToken = claimBaseline(mode = curMode, voiceVol = curVoice, musicVol = curMusic)
            claimed = true
            if (maxMusic > 0 && curMusic < targetMusic) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetMusic, 0)
            }
        }.onFailure {
            if (!claimed) {
                sessionToken = claimBaseline(mode = -1, voiceVol = -1, musicVol = -1)
            }
        }

        // 4. Transition HAL into MODE_IN_COMMUNICATION and wait for confirmation (API 31+)
        enterCommunicationModeAndWait(am, timeoutMs = 600L)

        // 5. Apply initial output routing (Speaker / Bluetooth / Wired / Earpiece) and
        // ensure the active route's per-device voice volume is at a comfortable level.
        applyDeviceRoute(am, speakerOn)
        ensureComfortCallVolume(am, speakerOn, confirmedByHalCallback = false)

        // 6. Watch OS mic mute, recording silencing, mode preemption, and comm device changes
        registerMicRecoveryWatchers(am)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerCommunicationDeviceWatcher(am)
        }
    }

    /**
     * Re-asserts communication mode, clears global hardware mic mute, re-acquires audio focus if
     * lost (e.g. during a concurrent SIM call or SIM-side mute/unmute), and reapplies routing.
     *
     * @return `true` if the mic was previously silenced/preempted by Android or another call and the
     *         native capture stream should be refreshed.
     */
    fun ensureMicReady(speakerOn: Boolean): Boolean {
        speakerPreferred = speakerOn
        if (released.get()) return false
        val am = audioManager ?: return false

        val wasSystemMuted = runCatching { am.isMicrophoneMute }.getOrDefault(false)
        if (wasSystemMuted) pendingDeviceReopen = true
        CallService.awaitMicrophoneForeground(context, timeoutMs = 400L)
        requestAudioFocus(am, forceRefresh = lostAudioFocus)
        runCatching { am.isMicrophoneMute = false }
        if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
            enterCommunicationModeAndWait(am, timeoutMs = 400L)
        }
        applyDeviceRoute(am, speakerOn)

        val stillPreempted = runCatching {
            val mode = am.mode
            mode != AudioManager.MODE_IN_COMMUNICATION && mode != AudioManager.MODE_NORMAL
        }.getOrDefault(false)
        val needsReopen = pendingDeviceReopen || wasSystemMuted || wasClientSilenced || hardwareMicMutedObserved || modeInterrupted
        if (!stillPreempted) {
            wasClientSilenced = false
            hardwareMicMutedObserved = false
            modeInterrupted = false
        } else {
            modeInterrupted = true
        }
        lastObservedMode = runCatching { am.mode }.getOrDefault(lastObservedMode)
        return needsReopen
    }

    fun consumePendingDeviceReopen() {
        pendingDeviceReopen = false
    }

    fun needsMicRecovery(): Boolean {
        if (released.get()) return false
        val systemMuted = runCatching { audioManager?.isMicrophoneMute == true }.getOrDefault(false)
        return systemMuted || wasClientSilenced || hardwareMicMutedObserved || modeInterrupted || pendingDeviceReopen
    }

    fun setSpeaker(speakerOn: Boolean) {
        speakerPreferred = speakerOn
        val am = audioManager ?: return
        runCatching { am.isMicrophoneMute = false }
        if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
            enterCommunicationModeAndWait(am, timeoutMs = 400L)
        }
        applyDeviceRoute(am, speakerOn)
        ensureComfortCallVolume(am, speakerOn, confirmedByHalCallback = false)
    }

    /**
     * Android stores STREAM_VOICE_CALL volume per output device (earpiece vs speakerphone),
     * and on API 31+ AudioPolicyManager switches hardware routes asynchronously hundreds of
     * milliseconds after `setCommunicationDevice()`, so only read/boost the per-device volume
     * once the HAL callback (or fallback timer) confirms the active route.
     */
    private fun ensureComfortCallVolume(
        am: AudioManager,
        speakerOn: Boolean,
        confirmedByHalCallback: Boolean,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val expectedType = if (speakerOn) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            if (!confirmedByHalCallback) {
                val token = sessionToken
                mainHandler.postDelayed({
                    if (!released.get() && isSessionOwner(token) && speakerPreferred == speakerOn) {
                        ensureComfortCallVolume(am, speakerOn, confirmedByHalCallback = true)
                    }
                }, 700L)
                return
            }
            val activeType = am.communicationDevice?.type
            val hasEarpiece = runCatching {
                am.availableCommunicationDevices.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            }.getOrDefault(true)
            val routeMatches = activeType == expectedType ||
                isExternalCommDeviceType(activeType ?: -1) ||
                (!hasEarpiece && activeType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) ||
                (!speakerOn && activeType == null)
            if (!routeMatches) return
        }
        val alreadyBoosted = if (speakerOn) boostedSpeakerVolume else boostedEarpieceVolume
        if (alreadyBoosted) return
        if (speakerOn) boostedSpeakerVolume = true else boostedEarpieceVolume = true
        runCatching {
            val maxVoice = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val curVoice = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            val targetVoice = (maxVoice * 0.85f).roundToInt().coerceIn(1, maxVoice.coerceAtLeast(1))
            val minComfortVoice = (maxVoice * 0.6f).roundToInt()
            if (maxVoice > 0 && curVoice < minComfortVoice) {
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, targetVoice, 0)
                Log.i(TAG, "Boosted STREAM_VOICE_CALL from $curVoice to $targetVoice (speaker=$speakerOn)")
            }
        }
    }

    fun release(deferModeResetMs: Long = 0L) {
        if (!released.compareAndSet(false, true)) return
        val am = audioManager ?: return

        unregisterMicRecoveryWatchers(am)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            commDeviceListener?.let { listener ->
                runCatching { am.removeOnCommunicationDeviceChangedListener(listener) }
            }
            commDeviceListener = null
        }

        val performTeardown = {
            // Only reset global AudioManager routing/mode/volumes if a newer call hasn't acquired an active session.
            val baseline = consumeRestoreIfOwner(sessionToken)
            if (baseline == null) {
                abandonAudioFocus(am)
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { am.clearCommunicationDevice() }
                } else {
                    @Suppress("DEPRECATION")
                    runCatching {
                        if (am.isBluetoothScoOn) {
                            am.stopBluetoothSco()
                            am.isBluetoothScoOn = false
                        }
                        am.isSpeakerphoneOn = false
                    }
                }

                runCatching {
                    if (am.mode != AudioManager.MODE_RINGTONE && baseline.mode >= 0) {
                        val targetMode = if (baseline.mode == AudioManager.MODE_RINGTONE) AudioManager.MODE_NORMAL else baseline.mode
                        am.mode = if (targetMode == AudioManager.MODE_IN_COMMUNICATION) AudioManager.MODE_NORMAL else targetMode
                    }
                }

                runCatching {
                    if (baseline.voiceVol >= 0) {
                        am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, baseline.voiceVol, 0)
                    }
                    if (baseline.musicVol >= 0) {
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, baseline.musicVol, 0)
                    }
                }

                abandonAudioFocus(am)
                Log.i(TAG, "Audio session released (mode=${am.mode})")
            }
        }

        if (deferModeResetMs > 0L && isSessionOwner(sessionToken)) {
            val token = sessionToken
            mainHandler.postDelayed({
                if (isSessionOwner(token)) {
                    performTeardown()
                }
            }, deferModeResetMs)
        } else {
            performTeardown()
        }
    }

    private fun notifyMicRecovery(forceReopenDevice: Boolean) {
        if (released.get() || activeSessionToken.get() != sessionToken) return
        val now = System.currentTimeMillis()
        val prev = lastRecoveryNotifyMs.get()
        if (now - prev < 250L) return
        if (!lastRecoveryNotifyMs.compareAndSet(prev, now)) return
        onMicRecoveryNeeded?.invoke(forceReopenDevice)
    }

    private fun registerMicRecoveryWatchers(am: AudioManager) {
        if (recordingCallback == null) {
            val recCb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                    if (released.get() || activeSessionToken.get() != sessionToken) return
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val silencedNow = configs?.any { cfg ->
                            cfg.isClientSilenced && (
                                cfg.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION ||
                                    cfg.clientAudioSource == MediaRecorder.AudioSource.MIC
                                )
                        } == true
                        if (silencedNow) {
                            if (!wasClientSilenced) {
                                Log.w(TAG, "Recording silenced by system audio policy (concurrent call/mute)")
                                mainHandler.postDelayed({
                                    if (!released.get() && activeSessionToken.get() == sessionToken && wasClientSilenced) {
                                        Log.i(TAG, "Recording still silenced after delay -> triggering mic recovery")
                                        notifyMicRecovery(forceReopenDevice = true)
                                    }
                                }, 700L)
                            }
                            wasClientSilenced = true
                            pendingDeviceReopen = true
                        } else if (wasClientSilenced) {
                            wasClientSilenced = false
                            pendingDeviceReopen = true
                            Log.i(TAG, "Recording unsilenced by system -> triggering mic recovery")
                            notifyMicRecovery(forceReopenDevice = true)
                        }
                    }
                }
            }
            runCatching {
                am.registerAudioRecordingCallback(recCb, mainHandler)
                recordingCallback = recCb
            }
        }

        if (micMuteReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != AudioManager.ACTION_MICROPHONE_MUTE_CHANGED) return
                    if (released.get() || activeSessionToken.get() != sessionToken) return
                    val mutedNow = am.isMicrophoneMute
                    Log.d(TAG, "System microphone mute changed -> muted=$mutedNow")
                    if (mutedNow) {
                        hardwareMicMutedObserved = true
                        pendingDeviceReopen = true
                    } else if (hardwareMicMutedObserved || wasClientSilenced || modeInterrupted) {
                        hardwareMicMutedObserved = false
                        pendingDeviceReopen = true
                        Log.i(TAG, "System microphone unmuted -> recovering VoIP mic capture")
                        notifyMicRecovery(forceReopenDevice = true)
                    }
                }
            }
            runCatching {
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    IntentFilter(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                micMuteReceiver = receiver
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeWatcher == null) {
            lastObservedMode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            val mw = AudioManager.OnModeChangedListener { newMode ->
                if (released.get() || activeSessionToken.get() != sessionToken) return@OnModeChangedListener
                val prevMode = lastObservedMode
                lastObservedMode = newMode
                val isPreemptedMode = newMode != AudioManager.MODE_IN_COMMUNICATION && newMode != AudioManager.MODE_NORMAL
                if (isPreemptedMode) {
                    modeInterrupted = true
                    pendingDeviceReopen = true
                    Log.d(TAG, "AudioManager mode preempted -> $newMode (prev=$prevMode)")
                } else if (newMode == AudioManager.MODE_IN_COMMUNICATION && modeInterrupted) {
                    modeInterrupted = false
                    pendingDeviceReopen = true
                    Log.i(TAG, "AudioManager returned to MODE_IN_COMMUNICATION -> recovering mic")
                    notifyMicRecovery(forceReopenDevice = true)
                } else if (newMode == AudioManager.MODE_NORMAL &&
                    (modeInterrupted || prevMode == AudioManager.MODE_IN_CALL || prevMode == AudioManager.MODE_RINGTONE)
                ) {
                    // Concurrent GSM call ended and Telecom dropped mode to MODE_NORMAL; reclaim comm mode + mic.
                    modeInterrupted = false
                    pendingDeviceReopen = true
                    Log.i(TAG, "AudioManager left preempted mode ($prevMode -> NORMAL) -> reclaiming mic")
                    notifyMicRecovery(forceReopenDevice = true)
                }
            }
            runCatching {
                am.addOnModeChangedListener(context.mainExecutor, mw)
                modeWatcher = mw
            }
        }
    }

    private fun unregisterMicRecoveryWatchers(am: AudioManager) {
        recordingCallback?.let { cb ->
            runCatching { am.unregisterAudioRecordingCallback(cb) }
        }
        recordingCallback = null

        micMuteReceiver?.let { rcv ->
            runCatching { context.unregisterReceiver(rcv) }
        }
        micMuteReceiver = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            modeWatcher?.let { mw ->
                runCatching { am.removeOnModeChangedListener(mw) }
            }
            modeWatcher = null
        }
    }

    private fun requestAudioFocus(am: AudioManager, forceRefresh: Boolean) {
        val existingFocus = focusRequest
        if (!forceRefresh && existingFocus != null) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
            Log.d(TAG, "AudioFocus change=$change")
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    lostAudioFocus = true
                    pendingDeviceReopen = true
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (lostAudioFocus) {
                        lostAudioFocus = false
                        pendingDeviceReopen = true
                        Log.i(TAG, "AudioFocus regained -> recovering mic & comm route")
                        notifyMicRecovery(forceReopenDevice = true)
                    }
                }
            }
        }

        val exclusive = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(focusListener)
            .build()

        val granted = runCatching {
            am.requestAudioFocus(exclusive) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }.getOrDefault(false)

        if (granted) {
            if (existingFocus != null && existingFocus != exclusive) {
                runCatching { am.abandonAudioFocusRequest(existingFocus) }
            }
            focusRequest = exclusive
            lostAudioFocus = false
            Log.d(TAG, "AudioFocus AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE granted")
            return
        }

        val transient = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(focusListener)
            .build()

        if (runCatching { am.requestAudioFocus(transient) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED }.getOrDefault(false)) {
            if (existingFocus != null && existingFocus != transient) {
                runCatching { am.abandonAudioFocusRequest(existingFocus) }
            }
            focusRequest = transient
            lostAudioFocus = false
            Log.d(TAG, "AudioFocus AUDIOFOCUS_GAIN_TRANSIENT granted (fallback)")
        } else {
            // Keep existing focus listener alive so Android still delivers AUDIOFOCUS_GAIN when the preemptor ends.
            Log.w(TAG, "AudioFocus request denied; retaining listener for regain")
        }
    }

    private fun abandonAudioFocus(am: AudioManager) {
        val req = focusRequest ?: return
        focusRequest = null
        runCatching { am.abandonAudioFocusRequest(req) }
    }

    private fun enterCommunicationModeAndWait(am: AudioManager, timeoutMs: Long) {
        if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
            Log.d(TAG, "AudioManager already in MODE_IN_COMMUNICATION")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
            return
        }

        val latch = CountDownLatch(1)
        val listener = AudioManager.OnModeChangedListener { newMode ->
            if (newMode == AudioManager.MODE_IN_COMMUNICATION || newMode == AudioManager.MODE_IN_CALL) {
                latch.countDown()
            }
        }
        runCatching {
            am.addOnModeChangedListener(context.mainExecutor, listener)
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            val reached = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            Log.i(TAG, "MODE_IN_COMMUNICATION transition confirmed=$reached currentMode=${am.mode}")
        }.onFailure {
            Log.w(TAG, "OnModeChangedListener wait failed: ${it.message}")
            runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
        }
        runCatching { am.removeOnModeChangedListener(listener) }
    }

    private fun registerCommunicationDeviceWatcher(am: AudioManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || commDeviceListener != null) return
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            Log.d(TAG, "Communication device changed -> type=${device?.type} name=${device?.productName}")
            if (device != null && !released.get() && isSessionOwner(sessionToken)) {
                when (device.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ->
                        ensureComfortCallVolume(am, speakerOn = true, confirmedByHalCallback = true)
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ->
                        ensureComfortCallVolume(am, speakerOn = false, confirmedByHalCallback = true)
                }
            }
        }
        runCatching {
            am.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
            commDeviceListener = listener
        }
    }

    internal data class AudioBaselineRestore(
        val mode: Int,
        val voiceVol: Int,
        val musicVol: Int,
    )

    companion object {
        private const val TAG = "CallAudioController"
        private val activeSessionToken = AtomicLong(0L)
        private val baselineLock = Any()
        private var savedOriginalMode: Int = -1
        private var savedOriginalVoiceVol: Int = -1
        private var savedOriginalMusicVol: Int = -1

        /**
         * Claims a monotonically increasing audio session token and captures the user's pre-call
         * audio mode and stream volumes once across consecutive or overlapping controller instances.
         */
        internal fun claimBaseline(mode: Int, voiceVol: Int, musicVol: Int): Long =
            synchronized(baselineLock) {
                val token = activeSessionToken.incrementAndGet()
                if (savedOriginalMode < 0 && mode >= 0) savedOriginalMode = mode
                if (savedOriginalVoiceVol < 0 && voiceVol >= 0) savedOriginalVoiceVol = voiceVol
                if (savedOriginalMusicVol < 0 && musicVol >= 0) savedOriginalMusicVol = musicVol
                token
            }

        /**
         * Returns the saved pre-call baseline and resets shared state only if [token] is still the
         * newest active session owner; otherwise returns `null` so the active session keeps owning it.
         */
        internal fun isSessionOwner(token: Long): Boolean =
            token > 0L && activeSessionToken.get() == token

        internal fun consumeRestoreIfOwner(token: Long): AudioBaselineRestore? =
            synchronized(baselineLock) {
                if (activeSessionToken.get() != token) return null
                val restore = AudioBaselineRestore(
                    mode = savedOriginalMode,
                    voiceVol = savedOriginalVoiceVol,
                    musicVol = savedOriginalMusicVol,
                )
                savedOriginalMode = -1
                savedOriginalVoiceVol = -1
                savedOriginalMusicVol = -1
                restore
            }

        private val EXTERNAL_HEADSET_TYPES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
        )

        fun isExternalCommDeviceType(type: Int): Boolean = type in EXTERNAL_HEADSET_TYPES

        fun selectTargetDeviceType(availableTypes: Collection<Int>, speakerOn: Boolean): Int? {
            if (speakerOn) {
                return AudioDeviceInfo.TYPE_BUILTIN_SPEAKER.takeIf { it in availableTypes }
                    ?: availableTypes.firstOrNull()
            }
            val externalPriority = intArrayOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            )
            for (pref in externalPriority) {
                if (pref in availableTypes) return pref
            }
            return AudioDeviceInfo.TYPE_BUILTIN_EARPIECE.takeIf { it in availableTypes }
                ?: AudioDeviceInfo.TYPE_BUILTIN_SPEAKER.takeIf { it in availableTypes }
                ?: availableTypes.firstOrNull()
        }

        fun applyDeviceRoute(am: AudioManager, speakerOn: Boolean) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    val devices = am.availableCommunicationDevices
                    val targetType = selectTargetDeviceType(devices.map { it.type }, speakerOn)
                    val target = targetType?.let { wanted -> devices.firstOrNull { it.type == wanted } }
                    if (target != null) {
                        val current = am.communicationDevice
                        if (current?.id != target.id) {
                            val ok = am.setCommunicationDevice(target)
                            Log.i(TAG, "setCommunicationDevice(type=${target.type}) -> $ok (speaker=$speakerOn)")
                        }
                    } else if (!speakerOn) {
                        am.clearCommunicationDevice()
                    }
                }.onFailure {
                    Log.w(TAG, "Failed applying communication device: ${it.message}")
                }
            } else {
                @Suppress("DEPRECATION")
                runCatching {
                    val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
                    val hasBt = AudioDeviceInfo.TYPE_BLUETOOTH_SCO in outputs
                    if (!speakerOn && hasBt) {
                        am.isSpeakerphoneOn = false
                        am.startBluetoothSco()
                        am.isBluetoothScoOn = true
                    } else {
                        if (am.isBluetoothScoOn) {
                            am.stopBluetoothSco()
                            am.isBluetoothScoOn = false
                        }
                        am.isSpeakerphoneOn = speakerOn
                    }
                }
            }
        }
    }
}
