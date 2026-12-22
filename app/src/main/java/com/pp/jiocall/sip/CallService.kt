package com.pp.jiocall.sip

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import androidx.compose.ui.graphics.toArgb
import com.pp.jiocall.App
import com.pp.jiocall.MainActivity
import com.pp.jiocall.R
import com.pp.jiocall.data.CallLogEntry
import com.pp.jiocall.update.UpdateChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the app alive while it is registered or in a call, and manages incoming
 * call heads-up notifications and full-screen intents.
 */
class CallService : Service() {
    private var isForeground = false
    private var currentType = -1
    private var currentNotificationId = -1
    private var lastMode: Int? = null
    private var lastTitle: String? = null
    private var lastText: String? = null
    private var lastStartedAt: Long? = null
    private var lastIsMuted: Boolean? = null
    private var lastIsSpeaker: Boolean? = null
    private var lastIsVideo: Boolean? = null

    private var lastStatusTitle: String? = null
    private var lastStatusText: String? = null
    private var cachedAvatarKey: String? = null
    private var cachedAvatarBitmap: Bitmap? = null
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var callJob: Job? = null
    private var updateCheckJob: Job? = null
    private var keepAliveScheduled = false
    private var keepAliveReceiverRegistered = false
    private var keepAliveWakeLock: PowerManager.WakeLock? = null
    private var activeCallWakeLock: PowerManager.WakeLock? = null
    private var activeCallWifiLock: WifiManager.WifiLock? = null

    private val keepAliveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_KEEPALIVE_HEARTBEAT) return
            keepAliveScheduled = false
            if (activeInstance !== this@CallService) return
            scheduleNextKeepAliveAlarm()
            runCatching {
                acquireShortWakeLock()
                val app = application as? App
                if (app != null) {
                    app.onKeepAliveHeartbeat { releaseShortWakeLock() }
                    app.checkForUpdateInBackground()
                } else {
                    releaseShortWakeLock()
                }
            }.onFailure { err ->
                releaseShortWakeLock()
                Log.w("CallService", "Keep-alive heartbeat error: ${err.message}")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ensureChannels()
        ContextCompat.registerReceiver(
            this,
            keepAliveReceiver,
            IntentFilter(ACTION_KEEPALIVE_HEARTBEAT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        keepAliveReceiverRegistered = true
        scheduleNextKeepAliveAlarm()
        observeCall()
        scheduleBackgroundUpdateCheck()
    }

    /** Checks GitHub for a new release while the service waits for incoming
     *  calls: once shortly after the service starts, then every
     *  [UpdateChecker.AUTO_CHECK_INTERVAL_MS] (5 min). The App-side throttle
     *  and the one-notification-per-version guard keep this from ever spamming;
     *  a found release is posted as an update notification. */
    private fun scheduleBackgroundUpdateCheck() {
        if (updateCheckJob?.isActive == true) return
        updateCheckJob = serviceScope.launch {
            delay(15_000L)
            while (isActive) {
                (application as? App)?.checkForUpdateInBackground()
                delay(UpdateChecker.AUTO_CHECK_INTERVAL_MS)
            }
        }
    }

    private fun observeCall() {
        val app = application as? App ?: return
        val engine = app.engine
        callJob?.cancel()
        callJob = serviceScope.launch {
            combine(engine.call, engine.speaker) { call, isSpeaker ->
                call to isSpeaker
            }.collect { (call, isSpeaker) ->
                if (call != null && !call.finished) {
                    acquireActiveCallLocks()
                    val callerName = call.name.ifEmpty { call.number.ifEmpty { "Call" } }
                    if (shouldShowIncomingNotification(call)) {
                        val incomingText = if (call.videoOffered) "Incoming video call" else "Incoming call"
                        dispatchNotification(MODE_INCOMING, callerName, incomingText, 0L, false, false)
                    } else {
                        val isVideo = call.video || call.videoActive || call.cameraOn || (call.answering && call.videoOffered)
                        val baseText = when (call.state) {
                            com.pp.jiocall.sip.CallState.DIALING -> "Dialing…"
                            com.pp.jiocall.sip.CallState.RINGING -> if (call.answering) "Connecting…" else "Ringing…"
                            com.pp.jiocall.sip.CallState.HELD -> if (call.recording) "On hold • REC" else "Call on hold"
                            com.pp.jiocall.sip.CallState.ACTIVE -> if (call.recording) "Ongoing call • REC" else "Ongoing call"
                            else -> "Call in progress"
                        }
                        // Name the SIP line so multi-account users can tell calls apart in the shade.
                        val statusText = if (call.accountTitle.isNotBlank()) "$baseText · ${call.accountTitle}" else baseText
                        dispatchNotification(MODE_ONGOING, callerName, statusText, call.startedAt, call.muted, isSpeaker, isVideo = isVideo)
                    }
                } else {
                    releaseActiveCallLocks()
                    val settings = app.settingsFlow.value
                    val hasEnabled = app.accountsFlow.value.any { it.enabled }
                    if (!settings.backgroundService || !hasEnabled) {
                        clearForegroundFlags()
                        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                        runCatching { getSystemService(NotificationManager::class.java)?.cancel(CALL_NOTIFICATION_ID) }
                        stopSelf()
                    } else if (isForeground) {
                        val (statusTitle, statusText) = resolveIdleStatus(app)
                        dispatchNotification(
                            MODE_STATUS,
                            lastStatusTitle ?: statusTitle,
                            lastStatusText ?: statusText,
                            0L,
                            false,
                            false,
                        )
                        runCatching { getSystemService(NotificationManager::class.java)?.cancel(CALL_NOTIFICATION_ID) }
                    } else {
                        runCatching { getSystemService(NotificationManager::class.java)?.cancel(CALL_NOTIFICATION_ID) }
                        lastMode = null
                        lastTitle = null
                        lastText = null
                    }
                }
            }
        }
    }

    private fun clearForegroundFlags() {
        isForeground = false
        setMicrophoneForegroundActive(false)
        currentType = -1
        currentNotificationId = -1
        lastMode = null
        lastTitle = null
        lastText = null
        lastStartedAt = null
        lastIsMuted = null
        lastIsSpeaker = null
        lastIsVideo = null
    }

    private fun resolveIdleStatus(app: App): Pair<String, String> {
        val registered = app.engine.statuses.value.values.count { it.state == RegState.REGISTERED }
        val text = if (registered > 0) "Registered — $registered account(s)" else "Connecting…"
        return getString(R.string.app_name) to text
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        callJob?.cancel()
        updateCheckJob?.cancel()
        cancelKeepAliveAlarm()
        if (keepAliveReceiverRegistered) {
            runCatching { unregisterReceiver(keepAliveReceiver) }
            keepAliveReceiverRegistered = false
        }
        runCatching {
            keepAliveWakeLock?.let { if (it.isHeld) it.release() }
        }
        releaseActiveCallLocks()
        clearForegroundFlags()
        super.onDestroy()
    }

    private fun ensureKeepAliveAlarmScheduled() {
        if (!keepAliveScheduled) scheduleNextKeepAliveAlarm()
    }

    private fun scheduleNextKeepAliveAlarm() {
        runCatching {
            val alarmManager = getSystemService(AlarmManager::class.java) ?: return
            val triggerAt = SystemClock.elapsedRealtime() + KEEPALIVE_INTERVAL_MS
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                keepAlivePendingIntent(),
            )
            keepAliveScheduled = true
        }.onFailure { err ->
            Log.w("CallService", "Failed to schedule keep-alive alarm: ${err.message}")
        }
    }

    private fun cancelKeepAliveAlarm() {
        keepAliveScheduled = false
        runCatching {
            val alarmManager = getSystemService(AlarmManager::class.java) ?: return
            alarmManager.cancel(keepAlivePendingIntent())
        }
    }

    private fun keepAlivePendingIntent(): PendingIntent {
        val intent = Intent(ACTION_KEEPALIVE_HEARTBEAT).setPackage(packageName)
        return PendingIntent.getBroadcast(
            this,
            KEEPALIVE_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun acquireShortWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        val wl = keepAliveWakeLock ?: pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "JioCall::KeepAliveHeartbeat",
        ).apply {
            setReferenceCounted(false)
            keepAliveWakeLock = this
        }
        if (!wl.isHeld) {
            wl.acquire(KEEPALIVE_WAKELOCK_MS)
        }
    }

    private fun releaseShortWakeLock() {
        runCatching {
            keepAliveWakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    private fun acquireActiveCallLocks() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null) {
                val wl = activeCallWakeLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "JioCall::ActiveCallCpu",
                ).apply {
                    setReferenceCounted(false)
                    activeCallWakeLock = this
                }
                if (!wl.isHeld) wl.acquire(2 * 60 * 60 * 1000L)
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            if (wm != null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                val wifiLock = activeCallWifiLock ?: wm.createWifiLock(mode, "JioCall::ActiveCallWifi").apply {
                    setReferenceCounted(false)
                    activeCallWifiLock = this
                }
                if (!wifiLock.isHeld) wifiLock.acquire()
            }
        }
    }

    private fun releaseActiveCallLocks() {
        runCatching {
            activeCallWakeLock?.let { if (it.isHeld) it.release() }
        }
        runCatching {
            activeCallWifiLock?.let { if (it.isHeld) it.release() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_DECLINE -> {
                if (!isForeground) {
                    ensureMinimalForegroundBeforeStop()
                }
                handleDeclineInternal()
                return START_STICKY
            }

            ACTION_TOGGLE_MUTE -> {
                val app = application as? App
                app?.engine?.toggleMute()
                val activeCall = app?.engine?.call?.value
                if (activeCall != null) {
                    reassertCallForeground(app, activeCall)
                } else if (!isForeground) {
                    ensureMinimalForegroundBeforeStop(app)
                }
                return START_STICKY
            }

            ACTION_TOGGLE_SPEAKER -> {
                val app = application as? App
                app?.engine?.toggleSpeaker()
                val activeCall = app?.engine?.call?.value
                if (activeCall != null) {
                    reassertCallForeground(app, activeCall)
                } else if (!isForeground) {
                    ensureMinimalForegroundBeforeStop(app)
                }
                return START_STICKY
            }

            ACTION_START -> {
                (application as? App)?.startBackgroundEngine(ensureService = false)
            }
        }

        val app = application as? App
        if (intent == null && app != null) {
            // OS restarted START_STICKY service after process kill/update: re-hydrate engine if still enabled.
            app.reloadFromStoreIfNeeded()
            val settings = app.settingsFlow.value
            val hasEnabled = app.accountsFlow.value.any { it.enabled }
            if (!settings.backgroundService || !hasEnabled) {
                isForeground = false
                setMicrophoneForegroundActive(false)
                currentNotificationId = -1
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            app.startBackgroundEngine(ensureService = false)
        }

        val mode = intent?.getIntExtra(
            EXTRA_MODE,
            if (intent.getBooleanExtra(EXTRA_IS_INCOMING, false)) MODE_INCOMING else MODE_STATUS,
        ) ?: MODE_STATUS
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: getString(R.string.app_name)
        val text = intent?.getStringExtra(EXTRA_TEXT)
            ?: (app?.let { resolveIdleStatus(it).second } ?: "Connecting…")
        val startedAt = intent?.getLongExtra(EXTRA_CALL_STARTED_AT, 0L) ?: 0L
        val isMuted = intent?.getBooleanExtra(EXTRA_IS_MUTED, false) ?: false
        val isSpeaker = intent?.getBooleanExtra(EXTRA_IS_SPEAKER, false) ?: false
        val isVideo = intent?.getBooleanExtra(EXTRA_IS_VIDEO, false) ?: false

        if (mode == MODE_INCOMING || mode == MODE_ONGOING) {
            val currentCall = app?.engine?.call?.value
            val stillValid = if (mode == MODE_INCOMING) {
                currentCall != null && shouldShowIncomingNotification(currentCall)
            } else {
                currentCall != null && !currentCall.finished
            }
            if (!stillValid) {
                val shouldStay = app?.let {
                    it.store.loadSettings().backgroundService && it.store.loadAccounts().any { acc -> acc.enabled }
                } == true
                if (shouldStay) {
                    val (statusTitle, statusText) = resolveIdleStatus(app)
                    dispatchNotification(
                        MODE_STATUS,
                        lastStatusTitle ?: statusTitle,
                        lastStatusText ?: statusText,
                        0L,
                        false,
                        false,
                    )
                } else {
                    if (!isForeground) {
                        ensureMinimalForegroundBeforeStop(app)
                    }
                    clearForegroundFlags()
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    val mgr = getSystemService(NotificationManager::class.java)
                    runCatching { mgr?.cancel(CALL_NOTIFICATION_ID) }
                    runCatching { mgr?.cancel(STATUS_NOTIFICATION_ID) }
                    stopSelf()
                }
                return START_NOT_STICKY
            }
        }

        if (mode == MODE_STATUS) {
            lastStatusTitle = title
            lastStatusText = text
            // If a call is currently active, DO NOT overwrite ongoing call notification with registration status,
            // but still satisfy the startForegroundService() contract on the active call notification!
            val currentCall = app?.engine?.call?.value
            if (currentCall != null && !currentCall.finished) {
                reassertCallForeground(app, currentCall)
                return START_STICKY
            }
            // Idle/status notifications belong only to the optional background service.
            // Without it, stop instead of leaving a "Ready" foreground service running.
            val bgSettings = app?.store?.loadSettings()
            val hasEnabledAccount = app?.store?.loadAccounts()?.any { it.enabled } == true
            if (bgSettings?.backgroundService != true || !hasEnabledAccount) {
                if (!isForeground) ensureMinimalForegroundBeforeStop(app)
                clearForegroundFlags()
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                runCatching { getSystemService(NotificationManager::class.java)?.cancel(STATUS_NOTIFICATION_ID) }
                stopSelf()
                return START_NOT_STICKY
            }
        }

        dispatchNotification(mode, title, text, startedAt, isMuted, isSpeaker, isVideo, forceStartForeground = true)
        return START_STICKY
    }

    private fun ensureMinimalForegroundBeforeStop(app: App? = application as? App) {
        runCatching {
            val fallbackStatus = statusNotification(
                getString(R.string.app_name),
                app?.let { resolveIdleStatus(it).second } ?: "Ready",
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    STATUS_NOTIFICATION_ID,
                    fallbackStatus,
                    resolveForegroundType(MODE_STATUS, false, Build.VERSION.SDK_INT),
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(STATUS_NOTIFICATION_ID, fallbackStatus, 0)
            } else {
                startForeground(STATUS_NOTIFICATION_ID, fallbackStatus)
            }
            isForeground = true
            currentNotificationId = STATUS_NOTIFICATION_ID
        }
    }

    private fun reassertCallForeground(app: App?, call: CallSnapshot) {
        val callerName = call.name.ifEmpty { call.number.ifEmpty { "Call" } }
        if (shouldShowIncomingNotification(call)) {
            val incomingText = if (call.videoOffered) "Incoming video call" else "Incoming call"
            dispatchNotification(MODE_INCOMING, callerName, incomingText, 0L, false, false, forceStartForeground = true)
        } else {
            val isVideo = call.video || call.videoActive || call.cameraOn || (call.answering && call.videoOffered)
            val baseText = when (call.state) {
                com.pp.jiocall.sip.CallState.DIALING -> "Dialing…"
                com.pp.jiocall.sip.CallState.RINGING -> if (call.answering) "Connecting…" else "Ringing…"
                com.pp.jiocall.sip.CallState.HELD -> if (call.recording) "On hold • REC" else "Call on hold"
                com.pp.jiocall.sip.CallState.ACTIVE -> if (call.recording) "Ongoing call • REC" else "Ongoing call"
                else -> "Call in progress"
            }
            val statusText = if (call.accountTitle.isNotBlank()) "$baseText · ${call.accountTitle}" else baseText
            dispatchNotification(
                mode = MODE_ONGOING,
                title = callerName,
                text = statusText,
                startedAt = call.startedAt,
                isMuted = call.muted,
                isSpeaker = app?.engine?.speaker?.value ?: false,
                isVideo = isVideo,
                forceStartForeground = true,
            )
        }
    }

    private fun dispatchNotification(
        mode: Int,
        title: String,
        text: String,
        startedAt: Long,
        isMuted: Boolean,
        isSpeaker: Boolean,
        isVideo: Boolean = false,
        forceStartForeground: Boolean = false,
    ) {
        if (!forceStartForeground &&
            isForeground &&
            mode == lastMode &&
            title == lastTitle &&
            text == lastText &&
            startedAt == lastStartedAt &&
            isMuted == lastIsMuted &&
            isSpeaker == lastIsSpeaker &&
            isVideo == lastIsVideo
        ) {
            return
        }

        val notif = when (mode) {
            MODE_INCOMING -> incomingNotification(title, text)
            MODE_ONGOING -> ongoingNotification(title, text, startedAt, isMuted, isSpeaker)
            else -> {
                ensureKeepAliveAlarmScheduled()
                statusNotification(title, text)
            }
        }

        val targetId = if (mode == MODE_STATUS) STATUS_NOTIFICATION_ID else CALL_NOTIFICATION_ID
        val prevId = currentNotificationId
        val manager = getSystemService(NotificationManager::class.java)

        // When returning to idle status notification, always cancel any call/incoming notification
        // immediately even if startForeground transition later degrades on background restriction.
        if (mode == MODE_STATUS) {
            runCatching { manager?.cancel(CALL_NOTIFICATION_ID) }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasMicPermission = ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
                // Use remoteMessaging for idle registration keepalive so Android 15+ BOOT_COMPLETED
                // never blocks startup; promote to PHONE_CALL / MICROPHONE only for active calls.
                val type = resolveForegroundType(
                    mode = mode,
                    hasMicPermission = hasMicPermission,
                    sdkInt = Build.VERSION.SDK_INT,
                    hasCameraPermission = hasCameraPermission(this),
                    isVideoCall = isVideo,
                )
                if (forceStartForeground || !isForeground || currentType != type || currentNotificationId != targetId) {
                    val appliedType = try {
                        startForeground(targetId, notif, type)
                        type
                    } catch (se: SecurityException) {
                        // Android 14+ may block CAMERA FGS from background even if CAMERA is granted;
                        // drop CAMERA first so MICROPHONE FGS stays intact for audio capture.
                        val cameraMask = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                        val withoutCamera = type and cameraMask.inv()
                        val mediaMask = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or cameraMask
                        val phoneCallOnly = type and mediaMask.inv()
                        val candidates = buildList {
                            add(withoutCamera)
                            add(phoneCallOnly)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                add(ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
                            }
                        }.filter { it != 0 && it != type }.distinct()
                        var startedType = 0
                        for (candidate in candidates) {
                            Log.w("CallService", "FGS promotion blocked (${se.message}); retrying with type=$candidate")
                            val ok = runCatching {
                                startForeground(targetId, notif, candidate)
                                startedType = candidate
                            }.isSuccess
                            if (ok) break
                        }
                        if (startedType == 0) {
                            Log.w("CallService", "All FGS fallbacks blocked (${se.message})")
                            // Never post a CallStyle notification without a running FGS.
                            val fallback = statusNotification(title, if (text.isBlank()) "Call in progress" else text)
                            runCatching { manager?.notify(targetId, fallback) }
                            ensureMinimalForegroundBeforeStop()
                            if (!isForeground) stopSelf()
                        }
                        startedType
                    }
                    if (appliedType != 0) {
                        isForeground = true
                        currentType = appliedType
                        currentNotificationId = targetId
                    }
                    setMicrophoneForegroundActive(
                        active = (appliedType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0,
                        settled = mode == MODE_ONGOING,
                    )
                } else {
                    manager?.notify(targetId, notif)
                    setMicrophoneForegroundActive(
                        active = (currentType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0,
                        settled = mode == MODE_ONGOING,
                    )
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (forceStartForeground || !isForeground || currentNotificationId != targetId) {
                    startForeground(targetId, notif, 0)
                    isForeground = true
                    currentNotificationId = targetId
                } else {
                    manager?.notify(targetId, notif)
                }
                setMicrophoneForegroundActive(mode == MODE_ONGOING, settled = mode == MODE_ONGOING)
            } else {
                if (forceStartForeground || !isForeground || currentNotificationId != targetId) {
                    startForeground(targetId, notif)
                    isForeground = true
                    currentNotificationId = targetId
                } else {
                    manager?.notify(targetId, notif)
                }
                setMicrophoneForegroundActive(mode == MODE_ONGOING, settled = mode == MODE_ONGOING)
            }
            if (prevId != -1 && prevId != targetId) {
                manager?.cancel(prevId)
            }
            lastMode = mode
            lastTitle = title
            lastText = text
            lastStartedAt = startedAt
            lastIsMuted = isMuted
            lastIsSpeaker = isSpeaker
            lastIsVideo = isVideo
        } catch (e: Exception) {
            setMicrophoneForegroundActive(false, settled = mode == MODE_ONGOING)
            Log.e("CallService", "Failed to start or update foreground service: ${e.message}", e)
            // Never post an ongoing CallStyle notification without a running FGS, and always clear
            // previous incoming/call notification if degrading back to idle status.
            if (mode == MODE_STATUS) {
                runCatching { manager?.cancel(CALL_NOTIFICATION_ID) }
                if (isForeground) {
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    isForeground = false
                    currentType = -1
                    currentNotificationId = -1
                }
                runCatching { manager?.notify(targetId, notif) }
            } else if (mode == MODE_INCOMING) {
                runCatching { manager?.notify(targetId, notif) }
                    .onFailure {
                        runCatching { manager?.notify(targetId, statusNotification(title, "Incoming call")) }
                    }
            } else {
                val fallback = statusNotification(title, text)
                runCatching { manager?.notify(targetId, fallback) }
            }
            // A service started with startForegroundService() must become foreground or stop.
            if (!isForeground) {
                ensureMinimalForegroundBeforeStop()
                if (!isForeground) stopSelf()
            }
        }
    }

    internal fun handleDeclineInternal() {
        val app = application as? App
        app?.engine?.hangup()
        val remaining = app?.engine?.call?.value
        if (remaining == null || remaining.finished) {
            lastMode = null
            lastTitle = null
            lastText = null
            val settings = app?.store?.loadSettings()
            val hasEnabled = app?.store?.loadAccounts()?.any { it.enabled } == true
            if (settings?.backgroundService == true && hasEnabled) {
                val (statusTitle, statusText) = resolveIdleStatus(app)
                dispatchNotification(
                    MODE_STATUS,
                    lastStatusTitle ?: statusTitle,
                    lastStatusText ?: statusText,
                    0L,
                    false,
                    false,
                )
            } else {
                clearForegroundFlags()
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
            }
            runCatching {
                getSystemService(NotificationManager::class.java)?.cancel(CALL_NOTIFICATION_ID)
            }
        }
    }

    private fun actionBroadcastPending(requestCode: Int, action: String): PendingIntent {
        val intent = Intent(this, CallActionReceiver::class.java).apply { this.action = action }
        return PendingIntent.getBroadcast(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun statusNotification(title: String, text: String): Notification {
        ensureChannels()
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_call)
            .setOngoing(true)
            .setShowWhen(false)
            .setSilent(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun incomingNotification(callerName: String, subtitle: String = "Incoming call"): Notification {
        ensureChannels()
        val fullScreenIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_CALL, true)
        }
        val fullScreenPending = PendingIntent.getActivity(
            this,
            1,
            fullScreenIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        // Open the activity directly: Android 12+ blocks an activity launch from a
        // service that a notification action started (notification trampoline).
        val answerIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_ANSWER_CALL, true)
            putExtra(EXTRA_OPEN_CALL, true)
        }
        val answerPending = PendingIntent.getActivity(
            this,
            2,
            answerIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val declinePending = actionBroadcastPending(3, ACTION_DECLINE)

        val avatarBitmap = callerAvatarBitmap(callerName, callerAccentColor(callerName, 0xFF1A73E8.toInt()))
        val avatarIcon = IconCompat.createWithBitmap(avatarBitmap)
        val caller = androidx.core.app.Person.Builder()
            .setName(callerName)
            .setIcon(avatarIcon)
            .setImportant(true)
            .build()

        val style = NotificationCompat.CallStyle.forIncomingCall(caller, declinePending, answerPending)

        return NotificationCompat.Builder(this, CHANNEL_INCOMING)
            .setStyle(style)
            .addPerson(caller)
            .setContentTitle(callerName)
            .setContentText(subtitle)
            .setLargeIcon(avatarBitmap)
            .setSmallIcon(R.drawable.ic_call)
            .setColor(0xFF1B72E8.toInt())
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSortKey("0000")
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setContentIntent(fullScreenPending)
            .setFullScreenIntent(fullScreenPending, true)
            .build()
    }

    private fun ongoingNotification(
        callerName: String,
        statusText: String,
        startedAt: Long,
        isMuted: Boolean,
        isSpeaker: Boolean,
    ): Notification {
        ensureChannels()

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(EXTRA_OPEN_CALL, true)
        }
        val openPending = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val hangupPending = actionBroadcastPending(11, ACTION_DECLINE)
        val mutePending = actionBroadcastPending(12, ACTION_TOGGLE_MUTE)
        val speakerPending = actionBroadcastPending(13, ACTION_TOGGLE_SPEAKER)

        val accentGreen = 0xFF1E8E3E.toInt()
        val avatarBitmap = callerAvatarBitmap(callerName, callerAccentColor(callerName, accentGreen))
        val avatarIcon = IconCompat.createWithBitmap(avatarBitmap)
        val caller = androidx.core.app.Person.Builder()
            .setName(callerName)
            .setIcon(avatarIcon)
            .setImportant(true)
            .build()

        val style = NotificationCompat.CallStyle.forOngoingCall(caller, hangupPending)

        val builder = NotificationCompat.Builder(this, CHANNEL_ONGOING)
            .setStyle(style)
            .addPerson(caller)
            .setContentTitle(callerName)
            .setContentText(statusText)
            .setLargeIcon(avatarBitmap)
            .setSmallIcon(R.drawable.ic_call)
            .setColor(accentGreen)
            .setColorized(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSortKey("0000")
            .setOngoing(true)
            .setContentIntent(openPending)
            .setOnlyAlertOnce(true)

        // Live One-UI-style chronometer timer in the status pill and expanded call card
        if (startedAt > 0) {
            builder.setWhen(startedAt)
                .setUsesChronometer(true)
                .setShowWhen(true)
        }

        // Quick action toggles in shade (CallStyle already supplies the red Hang up action)
        val muteLabel = if (isMuted) "Unmute" else "Mute"
        val muteIcon = if (isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic
        builder.addAction(muteIcon, muteLabel, mutePending)

        val speakerLabel = if (isSpeaker) "Earpiece" else "Speaker"
        builder.addAction(R.drawable.ic_volume_up, speakerLabel, speakerPending)

        return builder.build()
    }

    /** Matches the in-app avatar palette so the shade and the call screen agree on a caller's colour. */
    private fun callerAccentColor(name: String, fallback: Int): Int =
        runCatching { com.pp.jiocall.data.GooglePhoneColors.getAvatarColor(name).toArgb() }
            .getOrDefault(fallback)

    private fun callerAvatarBitmap(name: String, bgColor: Int): Bitmap {
        val initial = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "J"
        val cacheKey = "${initial}_$bgColor"
        cachedAvatarBitmap?.takeIf { !it.isRecycled && cachedAvatarKey == cacheKey }?.let { return it }

        val size = 96
        val bmp = createBitmap(size, size)
        val canvas = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bgPaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = 44f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val yPos = size / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(initial, size / 2f, yPos, textPaint)
        cachedAvatarKey = cacheKey
        cachedAvatarBitmap = bmp
        return bmp
    }

    private fun ensureChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return

        if (manager.getNotificationChannel(CHANNEL_STATUS) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_STATUS,
                    getString(R.string.call_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = getString(R.string.call_channel_description)
                    setShowBadge(false)
                },
            )
        }

        if (manager.getNotificationChannel(CHANNEL_ONGOING) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ONGOING,
                    "Ongoing Calls",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "Active call timer, quick controls, and live pill"
                    setShowBadge(true)
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
            )
        }

        if (manager.getNotificationChannel(CHANNEL_INCOMING) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_INCOMING,
                    "Incoming Calls",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Incoming call alerts and heads-up banner"
                    setShowBadge(true)
                    // Sound and vibration are handled continuously by SipEngine so updates never re-ding
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
            )
        }

        ensureMissedChannel(this, manager)
    }

    companion object {
        private const val CHANNEL_STATUS = "calls"
        private const val CHANNEL_ONGOING = "calls_ongoing_v6"
        private const val CHANNEL_INCOMING = "calls_incoming_v5"
        private const val CHANNEL_MISSED = "calls_missed_v1"
        private const val STATUS_NOTIFICATION_ID = 42
        private const val CALL_NOTIFICATION_ID = 43
        private const val MISSED_NOTIFICATION_ID = 44

        const val EXTRA_OPEN_CALL = "open_call"
        const val EXTRA_ANSWER_CALL = "answer_call"
        const val EXTRA_OPEN_RECENTS = "open_recents"
        const val EXTRA_AUTO_CALL_NUMBER = "auto_call_number"
        const val EXTRA_AUTO_CALL_VIDEO = "auto_call_video"

        const val MODE_STATUS = 0
        const val MODE_INCOMING = 1
        const val MODE_ONGOING = 2

        private const val EXTRA_MODE = "mode"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_IS_INCOMING = "is_incoming"
        private const val EXTRA_CALL_STARTED_AT = "call_started_at"
        private const val EXTRA_IS_MUTED = "is_muted"
        private const val EXTRA_IS_SPEAKER = "is_speaker"
        private const val EXTRA_IS_VIDEO = "is_video"

        const val ACTION_ANSWER = "com.pp.jiocall.ANSWER"
        const val ACTION_DECLINE = "com.pp.jiocall.DECLINE"
        const val ACTION_TOGGLE_MUTE = "com.pp.jiocall.TOGGLE_MUTE"
        const val ACTION_TOGGLE_SPEAKER = "com.pp.jiocall.TOGGLE_SPEAKER"
        const val ACTION_START = "com.pp.jiocall.START"
        const val ACTION_MISSED_CLEAR = "com.pp.jiocall.MISSED_CLEAR"
        const val ACTION_KEEPALIVE_HEARTBEAT = "com.pp.jiocall.KEEPALIVE_HEARTBEAT"
        private const val KEEPALIVE_INTERVAL_MS = 15 * 60_000L
        private const val KEEPALIVE_WAKELOCK_MS = 20_000L
        private const val KEEPALIVE_REQUEST_CODE = 1099

        private val micFgsLock = Object()
        @Volatile
        private var micFgsActive = false
        @Volatile
        private var micFgsSettled = false
        @Volatile
        private var activeInstance: CallService? = null

        internal fun cancelCallNotification(context: Context) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(CALL_NOTIFICATION_ID)
            }
            activeInstance?.let { svc ->
                svc.lastMode = null
                svc.lastTitle = null
                svc.lastText = null
            }
        }

        private fun ensureMissedChannel(context: Context, manager: NotificationManager) {
            if (manager.getNotificationChannel(CHANNEL_MISSED) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_MISSED,
                    "Missed Calls",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Missed call alerts with Call back and Clear actions"
                    setShowBadge(true)
                    enableVibration(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
            )
        }

        /** Shows or updates one grouped missed-call notification with an unread count badge. */
        internal fun refreshMissedNotification(context: Context) {
            runCatching {
                val app = context.applicationContext as? App ?: return
                val manager = context.getSystemService(NotificationManager::class.java) ?: return
                val unread = app.store.loadCalls()
                    .filter { it.missed && it.unread }
                    .sortedByDescending { it.startedAt }
                if (unread.isEmpty()) {
                    manager.cancel(MISSED_NOTIFICATION_ID)
                    return
                }
                ensureMissedChannel(context, manager)
                val latest = unread.first()
                val formatted = com.pp.jiocall.data.PhoneUtils.formatForDisplay(latest.number).ifBlank { latest.number }
                val latestName = latest.name.ifBlank { formatted.ifBlank { "Unknown" } }
                val title = if (unread.size == 1) latestName else "${unread.size} missed calls"
                val text = if (unread.size == 1) {
                    "Missed call • ${latest.formattedTimestamp()}"
                } else {
                    "Latest: $latestName • ${latest.formattedTimestamp()}"
                }

                val openRecents = PendingIntent.getActivity(
                    context,
                    30,
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(EXTRA_OPEN_RECENTS, true)
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val clearPending = PendingIntent.getBroadcast(
                    context,
                    31,
                    Intent(context, CallActionReceiver::class.java).apply { action = ACTION_MISSED_CLEAR },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )

                val builder = NotificationCompat.Builder(context, CHANNEL_MISSED)
                    .setSmallIcon(R.drawable.ic_call)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setColor(0xFFE53935.toInt())
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setShowWhen(true)
                    .setWhen(latest.startedAt)
                    .setNumber(unread.size)
                    .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
                    .setAutoCancel(true)
                    .setContentIntent(openRecents)
                    .setDeleteIntent(clearPending)

                if (latest.number.isNotBlank()) {
                    val callBack = PendingIntent.getActivity(
                        context,
                        32,
                        Intent(context, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            putExtra(EXTRA_AUTO_CALL_NUMBER, latest.number)
                            putExtra(EXTRA_AUTO_CALL_VIDEO, false)
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    builder.addAction(R.drawable.ic_call, "Call back", callBack)
                    val video = PendingIntent.getActivity(
                        context,
                        33,
                        Intent(context, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            putExtra(EXTRA_AUTO_CALL_NUMBER, latest.number)
                            putExtra(EXTRA_AUTO_CALL_VIDEO, true)
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    builder.addAction(R.drawable.ic_videocam, "Video", video)
                }
                builder.addAction(R.drawable.ic_delete, "Clear", clearPending)

                if (unread.size > 1) {
                    val inbox = NotificationCompat.InboxStyle().setBigContentTitle(title)
                    unread.take(5).forEach { e ->
                        val n = e.name.ifBlank {
                            com.pp.jiocall.data.PhoneUtils.formatForDisplay(e.number).ifBlank { e.number }
                        }
                        inbox.addLine("$n • ${e.formattedTimestamp()}")
                    }
                    if (unread.size > 5) {
                        inbox.setSummaryText("+${unread.size - 5} more missed calls")
                    }
                    builder.setStyle(inbox)
                }

                manager.notify(MISSED_NOTIFICATION_ID, builder.build())
            }
        }

        internal fun notifyMissed(context: Context, entry: CallLogEntry) {
            refreshMissedNotification(context)
        }

        internal fun clearMissedNotification(context: Context) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(MISSED_NOTIFICATION_ID)
            }
        }

        internal fun handleNotificationAction(
            context: Context,
            action: String,
            intent: Intent? = null,
            onComplete: (() -> Unit)? = null,
        ) {
            val app = context.applicationContext as? App
            if (app == null) {
                onComplete?.invoke()
                return
            }
            when (action) {
                ACTION_MISSED_CLEAR -> {
                    app.markMissedCallsSeen(sync = true, onFinished = onComplete)
                }
                ACTION_DECLINE -> {
                    try {
                        val running = activeInstance
                        if (running != null) {
                            running.handleDeclineInternal()
                        } else {
                            app.engine.hangup()
                            val remaining = app.engine.call.value
                            if (remaining == null || remaining.finished) {
                                cancelCallNotification(context)
                            }
                        }
                    } finally {
                        onComplete?.invoke()
                    }
                }

                ACTION_TOGGLE_MUTE -> {
                    try {
                        app.engine.toggleMute()
                    } finally {
                        onComplete?.invoke()
                    }
                }

                ACTION_TOGGLE_SPEAKER -> {
                    try {
                        app.engine.toggleSpeaker()
                    } finally {
                        onComplete?.invoke()
                    }
                }

                else -> onComplete?.invoke()
            }
        }

        private fun setMicrophoneForegroundActive(active: Boolean, settled: Boolean = active) {
            synchronized(micFgsLock) {
                micFgsActive = active
                if (settled) micFgsSettled = true
                if (active || settled) micFgsLock.notifyAll()
            }
        }

        /**
         * Waits briefly for [CallService] to finish promoting to `FOREGROUND_SERVICE_TYPE_MICROPHONE`
         * before opening `AudioRecord` so Android 11-17 does not silence the capture stream when
         * transitioning out of the idle `REMOTE_MESSAGING` service type.
         */
        fun awaitMicrophoneForeground(context: Context, timeoutMs: Long = 1200L): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) return false
            if (micFgsActive) return true
            synchronized(micFgsLock) { micFgsSettled = false }
            // Actively request ongoing MIC+PHONE_CALL foreground promotion in case AsyncFlow hasn't dispatched yet
            val snap = (context.applicationContext as? App)?.engine?.call?.value
            val speaker = (context.applicationContext as? App)?.engine?.speaker?.value ?: false
            if (snap != null && shouldShowIncomingNotification(snap)) {
                return false
            }
            if (snap != null && !snap.finished) {
                val title = snap.name.ifEmpty { snap.number.ifEmpty { "Call" } }
                val status = if (snap.answered) "Ongoing call" else "Connecting…"
                val isVideo = snap.video || snap.videoActive || snap.cameraOn || (snap.answering && snap.videoOffered)
                showOngoing(context, title, status, snap.startedAt, snap.muted, speaker, isVideo = isVideo)
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(micFgsLock) {
                while (!micFgsActive && !micFgsSettled) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) break
                    runCatching { micFgsLock.wait(remaining) }
                }
                return micFgsActive
            }
        }

        internal fun shouldShowIncomingNotification(call: CallSnapshot): Boolean =
            !call.outgoing && !call.answering && call.state == com.pp.jiocall.sip.CallState.RINGING

        @SuppressLint("InlinedApi")
        internal fun resolveForegroundType(
            mode: Int,
            hasMicPermission: Boolean,
            sdkInt: Int,
            hasCameraPermission: Boolean = false,
            isVideoCall: Boolean = false,
        ): Int = when {
            mode == MODE_STATUS && sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            mode == MODE_ONGOING && hasMicPermission ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    (if (hasCameraPermission && isVideoCall) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
            else ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        }

        internal fun hasCameraPermission(context: Context): Boolean = runCatching {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        private fun startServiceSafely(context: Context, intent: Intent) {
            val started = runCatching { ContextCompat.startForegroundService(context, intent) }.isSuccess
            if (started) return
            val mode = intent.getIntExtra(EXTRA_MODE, MODE_STATUS)
            if (mode == MODE_STATUS) return
            val title = intent.getStringExtra(EXTRA_TITLE) ?: context.getString(R.string.app_name)
            val text = intent.getStringExtra(EXTRA_TEXT)
                ?: if (mode == MODE_INCOMING) "Incoming call" else "Call in progress"
            notifyPlainCall(context, title, text)
        }

        /** Android 12+ can reject startForegroundService() from the background; still show a plain alert. */
        private fun notifyPlainCall(context: Context, title: String, text: String) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    manager.getNotificationChannel(CHANNEL_INCOMING) == null
                ) {
                    manager.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_INCOMING,
                            "Incoming Calls",
                            NotificationManager.IMPORTANCE_HIGH,
                        ).apply {
                            setSound(null, null)
                            enableVibration(false)
                            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                        },
                    )
                }
                val open = PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(EXTRA_OPEN_CALL, true)
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val notif = NotificationCompat.Builder(context, CHANNEL_INCOMING)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(R.drawable.ic_call)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build()
                manager.notify(CALL_NOTIFICATION_ID, notif)
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, CallService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, MODE_STATUS)
            }
            startServiceSafely(context, intent)
        }

        fun update(context: Context, title: String, text: String) {
            val intent = Intent(context, CallService::class.java).apply {
                putExtra(EXTRA_MODE, MODE_STATUS)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
            }
            startServiceSafely(context, intent)
        }

        fun showIncoming(context: Context, callerName: String) {
            val intent = Intent(context, CallService::class.java).apply {
                putExtra(EXTRA_MODE, MODE_INCOMING)
                putExtra(EXTRA_TITLE, callerName)
                putExtra(EXTRA_IS_INCOMING, true)
            }
            startServiceSafely(context, intent)
        }

        fun showOngoing(
            context: Context,
            callerName: String,
            statusText: String,
            startedAt: Long,
            isMuted: Boolean,
            isSpeaker: Boolean,
            isVideo: Boolean = false,
        ) {
            val intent = Intent(context, CallService::class.java).apply {
                putExtra(EXTRA_MODE, MODE_ONGOING)
                putExtra(EXTRA_TITLE, callerName)
                putExtra(EXTRA_TEXT, statusText)
                putExtra(EXTRA_CALL_STARTED_AT, startedAt)
                putExtra(EXTRA_IS_MUTED, isMuted)
                putExtra(EXTRA_IS_SPEAKER, isSpeaker)
                putExtra(EXTRA_IS_VIDEO, isVideo)
            }
            startServiceSafely(context, intent)
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, CallService::class.java)) }
        }
    }
}
